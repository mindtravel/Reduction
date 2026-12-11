package com.mindtravel.reduction.platform.android.ui.overlay

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.CardWriteGeneration
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID

class OverlayCardEditorTest {
    @get:Rule val temporary = TemporaryFolder()

    private inner class Fixture {
        private val directory = temporary.newFolder()
        val store = PersonalStore(JdbcLedger(File(directory, "personal.sqlite3")))
        val cards = CardRepository(store, File(directory, ".cards-render"))
        val id = cards.create("原目录/笔记", "原文").value
        val journal = File(directory, "journal").apply { mkdirs() }
        val sent = mutableListOf<String>()
        val records = JSONArray()
        var failWrites = false
        var failClear = false

        fun file(key: String) = File(journal, key.replace(':', '_') + ".json")
        fun body() = CardDocument.from(requireNotNull(cards.read(id)))
        fun revision() = JSONObject(cards.cardEditorSnapshot(id)).getString("revision")
        fun changeScope() {
            // A managed restore advances the write scope even when the library ID stays the same.
            CardWriteGeneration.rotate(directory)
        }
        fun externalWrite(text: String) {
            val snapshot = JSONObject(cards.cardEditorSnapshot(id))
            val request = JSONObject().put("scope", snapshot.getString("scope"))
                .put("operationId", UUID.randomUUID().toString()).put("action", "save")
                .put("cardId", id).put("revision", snapshot.getString("revision")).put("content", text)
            assertEquals("saved", JSONObject(cards.submitCardWrite(request.toString())).getString("status"))
        }
        fun editor(submit: (String) -> String = cards::submitCardWrite) = OverlayCardEditor(cards,
            read = { key -> file(key).takeIf(File::exists)?.readText() },
            write = { key, value ->
                if (failWrites || value == null && failClear) false
                else if (value == null) !file(key).exists() || file(key).delete()
                else { file(key).writeText(value); true }
            },
            submit = { request -> sent += request; submit(request) },
            observe = { event, state ->
                val persisted = JSONArray(journal.listFiles().orEmpty().filter(File::isFile).map { it.readText() })
                records.put(JSONObject().put("event", event).put("state", state).put("evidence", JSONObject()
                    .put("cardId", id).put("storedBody", body()).put("storedRevision", revision())
                    .put("scope", cards.cardWriteScope()).put("submittedRequests", JSONArray(sent))
                    .put("persistedJournals", persisted)))
            })
        fun trace(name: String) = JSONObject().put("id", name).put("records", records)
    }

    @Test fun nativeSaveTransitionsUseTheRealCardStoreAndDurableJournal() {
        val trace = File("build/reports/overlay-card-save/trace.json")
        check(!trace.exists() || trace.delete())
        val scenarios = JSONArray()

        Fixture().let { f ->
            val editor = f.editor()
            editor.open(f.id)
            assertTrue(editor.update("已保存的新正文"))
            assertEquals("saved", editor.save("已保存的新正文").status)
            assertEquals(CardDocument.from("已保存的新正文"), f.body())
            assertNull(editor.draft)
            assertEquals(0, f.journal.listFiles()!!.size)
            assertEquals(1, f.sent.size)
            scenarios.put(f.trace("save"))
        }

        Fixture().let { f ->
            val first = f.editor()
            first.open(f.id)
            first.update("关闭浮窗前的草稿")
            val restored = f.editor()
            assertEquals("关闭浮窗前的草稿", restored.open(f.id)!!.text)
            assertEquals("saved", restored.save(restored.draft!!.text).status)
            assertEquals(CardDocument.from("关闭浮窗前的草稿"), f.body())
            scenarios.put(f.trace("reopen-draft"))
        }

        Fixture().let { f ->
            val first = f.editor { request ->
                f.cards.submitCardWrite(request)
                throw IOException("receipt lost after commit")
            }
            first.open(f.id)
            assertEquals("pending", first.save("第一版").status)
            val originalRequest = first.draft!!.pending!!
            val committedRevision = f.revision()
            val restored = f.editor()
            assertEquals(originalRequest, restored.open(f.id)!!.pending)
            assertTrue(restored.update("等待时继续写的第二版"))
            assertEquals("saved_earlier", restored.save(restored.draft!!.text).status)
            assertEquals(listOf(originalRequest, originalRequest), f.sent)
            assertEquals(committedRevision, f.revision())
            assertEquals(CardDocument.from("第一版"), f.body())
            assertEquals("等待时继续写的第二版", restored.draft!!.text)
            assertEquals("saved", restored.save(restored.draft!!.text).status)
            assertEquals(CardDocument.from("等待时继续写的第二版"), f.body())
            assertNotEquals(JSONObject(originalRequest).getString("operationId"), JSONObject(f.sent.last()).getString("operationId"))
            scenarios.put(f.trace("lost-receipt-reopen-and-later-edit"))
        }

        for (change in listOf("move", "attachment", "purpose", "changed-and-restored")) Fixture().let { f ->
            val editor = f.editor()
            editor.open(f.id)
            val before = f.revision()
            editor.update("浮窗旧版本上的编辑")
            when (change) {
                "move" -> assertTrue(f.cards.moveThroughEditor(f.id, "新目录/笔记"))
                "attachment" -> f.cards.attach(f.id, "原件.txt", "text/plain", ByteArrayInputStream("原件内容".toByteArray()))
                "purpose" -> assertTrue(f.cards.save("原目录/笔记", "原文", "新用途"))
                else -> { f.externalWrite("临时新正文"); f.externalWrite("原文") }
            }
            assertNotEquals(before, f.revision())
            val current = f.revision()
            val attachments = f.cards.listAttachments(f.id).map { it.id }
            assertEquals("version_conflict", editor.save(editor.draft!!.text).status)
            assertEquals(CardDocument.from("原文"), f.body())
            assertEquals(current, f.revision())
            assertEquals(attachments, f.cards.listAttachments(f.id).map { it.id })
            assertEquals("浮窗旧版本上的编辑", editor.draft!!.text)
            assertNull(editor.draft!!.pending)
            assertTrue(f.file(editor.draft!!.key).readText().contains("浮窗旧版本上的编辑"))
            scenarios.put(f.trace("conflict-$change"))
        }

        Fixture().let { f ->
            val editor = f.editor()
            editor.open(f.id)
            editor.update("不能丢掉的草稿")
            f.failWrites = true
            assertEquals("storage_error", editor.save("不能丢掉的草稿").status)
            assertTrue(f.sent.isEmpty())
            assertEquals(CardDocument.from("原文"), f.body())
            assertEquals("不能丢掉的草稿", editor.draft!!.text)
            scenarios.put(f.trace("journal-write-failure"))
        }

        Fixture().let { f ->
            val editor = f.editor()
            editor.open(f.id)
            val originalScope = editor.draft!!.scope
            f.changeScope()
            assertEquals("scope_changed", editor.save("原库草稿").status)
            assertTrue(f.sent.isEmpty())
            assertEquals(originalScope, editor.draft!!.scope)
            assertEquals(CardDocument.from("原文"), f.body())
            scenarios.put(f.trace("scope-before-save"))
        }

        Fixture().let { f ->
            val editor = f.editor { request -> f.changeScope(); f.cards.submitCardWrite(request) }
            editor.open(f.id)
            assertEquals("scope_changed", editor.save("不能写进新库").status)
            assertNotNull(editor.draft!!.pending)
            assertEquals(CardDocument.from("原文"), f.body())
            scenarios.put(f.trace("scope-during-submit"))
        }

        for (failure in listOf("scope", "storage")) Fixture().let { f ->
            val editor = f.editor { request -> f.cards.submitCardWrite(request); throw IOException("lost") }
            editor.open(f.id)
            assertEquals("pending", editor.save("待核对的保存").status)
            val request = editor.draft!!.pending
            val journal = f.file(editor.draft!!.key).readText()
            if (failure == "scope") f.changeScope() else f.failWrites = true
            assertEquals(if (failure == "scope") "scope_changed" else "storage_error", editor.save(editor.draft!!.text).status)
            assertEquals(1, f.sent.size)
            assertEquals(request, editor.draft!!.pending)
            assertEquals(journal, f.file(editor.draft!!.key).readText())
            scenarios.put(f.trace("pending-$failure"))
        }

        Fixture().let { f ->
            val editor = f.editor()
            editor.open(f.id)
            f.failClear = true
            assertEquals("storage_error", editor.save("已经提交但日志未清理").status)
            val request = editor.draft!!.pending
            val committedRevision = f.revision()
            assertEquals(CardDocument.from("已经提交但日志未清理"), f.body())
            f.failClear = false
            assertEquals("saved", editor.save(editor.draft!!.text).status)
            assertEquals(listOf(request, request), f.sent)
            assertEquals(committedRevision, f.revision())
            assertNull(editor.draft)
            scenarios.put(f.trace("journal-cleanup-failure"))
        }

        Fixture().let { f ->
            lateinit var editor: OverlayCardEditor
            val other = f.cards.create("另一张卡", "其他原文").value
            editor = f.editor { request ->
                assertEquals("pending", editor.save("重入提交").status)
                assertThrows(IllegalStateException::class.java) { editor.open(other) }
                f.cards.submitCardWrite(request)
            }
            editor.open(f.id)
            assertEquals("saved", editor.save("唯一提交").status)
            assertEquals(1, f.sent.size)
            assertEquals(CardDocument.from("唯一提交"), f.body())
            assertEquals("其他原文", f.cards.read(other))
            scenarios.put(f.trace("reentrant-save-rejected"))
        }

        requireNotNull(trace.parentFile).mkdirs()
        trace.writeText(JSONObject().put("schema", 1).put("contract", "android-overlay-card-save")
            .put("producer", "OverlayCardEditorTest").put("scenarios", scenarios).toString(2))
    }

    @Test fun malformedPersistedDraftIsPreservedWithoutSubmitting() {
        val f = Fixture()
        val first = f.editor()
        val key = first.open(f.id)!!.key
        val corrupted = JSONObject(f.file(key).readText()).put("text", 42).toString()
        f.file(key).writeText(corrupted)
        assertThrows(IllegalArgumentException::class.java) { f.editor().open(f.id) }
        assertEquals(corrupted, f.file(key).readText())
        assertTrue(f.sent.isEmpty())
        assertEquals(CardDocument.from("原文"), f.body())
    }
}

private fun CardRepository.moveThroughEditor(id: String, target: String): Boolean {
    val snapshot = JSONObject(cardEditorSnapshot(id))
    val request = JSONObject().put("scope", snapshot.getString("scope"))
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "move").put("cardId", id)
        .put("revision", snapshot.getString("revision")).put("path", target)
    return JSONObject(submitCardWrite(request.toString())).getString("status") == "moved"
}
