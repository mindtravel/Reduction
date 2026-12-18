package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalBaseline
import com.mindtravel.reduction.data.sync.PersonalMerge
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.QuickEdit
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The one card write entry: stamps, message batches, version conflicts and protection, and quick_edit's limits. */
class QuickEditTest {
    private val library = LibraryId.new()
    private fun store() = PersonalStore(JdbcLedger(File(Files.createTempDirectory("quick-edit-").toFile(), "personal.sqlite3")), library)
    private fun cards(store: PersonalStore = store()) = CardRepository(store, Files.createTempDirectory("quick-edit-cache-").toFile())
    private fun card(body: String) = "<!doctype html><html><head></head><body>$body</body></html>"
    private fun change(action: String, text: String, card: String? = null, ref: String? = null) =
        JSONObject().put("do", action).put("text", text).apply { card?.let { put("card", it) }; ref?.let { put("ref", it) } }
    private fun quick(cards: CardRepository, message: String, vararg changes: JSONObject, pointer: JSONObject? = null) =
        QuickEdit(cards, message, pointer).executeWithOutcome(JSONObject().put("changes", JSONArray(changes.toList())).toString())
    private fun by(cards: CardRepository, id: String): List<String?> = cards.blockStamps(id).let { stamps ->
        (0 until stamps.length()).map { stamps.optJSONObject(it)?.getString("by") }
    }
    private val worker = CardRepository.WriteOrigin(from = "task:t1")

    @Test fun stampsAreHiddenAndAnOldCardCountsAsTheUsers() {
        val cards = cards()
        val id = cards.create("笔记", card("<p>一</p><p>二</p>")).value
        cards.cardTransaction { setMeta("card-stamps:$id", null) }  // a card saved before stamps existed
        assertEquals(listOf(null, null), by(cards, id))
        quick(cards, "m1", change("add", "三", id))
        assertEquals(listOf(null, null, "assistant"), by(cards, id))
        val stamp = cards.blockStamps(id).getJSONObject(2)
        assertEquals(CardRepository.messageBatchKey("m1"), stamp.getString("from"))
        assertTrue(stamp.getLong("at") > 0)
        assertFalse("the stamp never enters the card text", cards.read(id)!!.contains("assistant"))
        assertEquals(card("<p>一</p><p>二</p><p>三</p>"), cards.document(id))
        val snapshot = JSONObject(cards.cardEditorSnapshot(id))
        assertEquals(3, snapshot.getJSONArray("stamps").length())
    }

    @Test fun aWorkerMayNotChangeTheUsersBlockButMayAddAndChangeItsOwn() {
        val cards = cards()
        val id = cards.create("笔记", card("<p>用户写的</p>")).value
        assertEquals(listOf("self"), by(cards, id))
        val refused = assertThrows(ToolProblem::class.java) {
            cards.withChangeSource(CardChangeSource.assistant("任务"), worker) { cards.save(id, card("<p>改掉</p>")) }
        }
        assertEquals("protected", refused.code)
        assertEquals(card("<p>用户写的</p>"), cards.document(id))
        cards.withChangeSource(CardChangeSource.assistant("任务"), worker) { cards.save(id, card("<p>用户写的</p><p>执行者加的</p>")) }
        cards.withChangeSource(CardChangeSource.assistant("任务"), worker) { cards.save(id, card("<p>用户写的</p><p>执行者改的</p>")) }
        assertEquals(listOf("self", "assistant"), by(cards, id))
        assertEquals("task:t1", cards.blockStamps(id).getJSONObject(1).getString("from"))
    }

    @Test fun quickEditMayChangeTheUsersBlockBecauseTheUserAsked() {
        val cards = cards()
        val id = cards.create("笔记", card("<p>一</p><p>二</p>")).value
        val ref = cards.pointerRef(id, 2)!!
        quick(cards, "m1", change("edit", "二改"), pointer = JSONObject().put("cardId", id).put("ref", ref))
        assertEquals("the pointer filled in the block", card("<p>一</p><p>二改</p>"), cards.document(id))
        assertEquals(listOf("self", "assistant"), by(cards, id))
    }

    @Test fun aProgramCardIsReadOnly() {
        val cards = cards()
        cards.publishTaskLedger(card("<p>计划</p>"), "计划")
        val refused = assertThrows(ToolProblem::class.java) { quick(cards, "m1", change("add", "加一句", CardRepository.TASK_LEDGER_ID)) }
        assertEquals("permission", refused.code)
    }

    @Test fun aStaleBlockOrALaterChangeIsAVersionConflict() {
        val cards = cards()
        val id = cards.create("笔记", card("<p>一</p><p>二</p>")).value
        val ref = cards.pointerRef(id, 1)!!
        assertTrue(cards.save(id, card("<p>一</p><p>用户刚改</p>")))
        val stale = assertThrows(ToolProblem::class.java) { quick(cards, "m1", change("edit", "覆盖", id, ref)) }
        assertEquals("version_conflict", stale.code)
        val revision = cards.lifecycleRevision(id)
        assertTrue(cards.save(id, card("<p>一</p><p>又改</p>")))
        assertEquals("version_conflict", cards.writeRead(id, revision, card("<p>旧版</p>")))
        assertEquals(card("<p>一</p><p>又改</p>"), cards.document(id))
    }

    @Test fun limitsAreThreeCardsAndTwoThousandCharacters() {
        val cards = cards()
        val ids = (1..4).map { cards.create("卡$it", card("<p>原</p>")).value }
        val four = assertThrows(ToolProblem::class.java) { quick(cards, "m1", *ids.map { change("add", "加", it) }.toTypedArray()) }
        assertEquals(QuickEdit.TOO_LARGE, four.message)
        val long = assertThrows(ToolProblem::class.java) { quick(cards, "m1", change("add", "字".repeat(2001), ids[0])) }
        assertEquals("too_large", long.code)
        assertNull("nothing was written", QuickEdit.undo(cards, "m1"))
        quick(cards, "m1", *ids.take(3).map { change("add", "加", it) }.toTypedArray())
        assertNotNull(QuickEdit.undo(cards, "m1"))
    }

    @Test fun todosAreKeptOnTheTodoCard() {
        val cards = cards()
        quick(cards, "m1", change("todo", "买牛奶"))
        val id = cards.resolve(QuickEdit.TODO_CARD)!!.id.value
        assertTrue(cards.document(id)!!.contains("☐ 买牛奶"))
        quick(cards, "m2", change("done", "买牛奶"))
        assertTrue(cards.document(id)!!.contains("☑ 买牛奶"))
    }

    @Test fun oneMessagesEditsUndoTogetherAcrossSync() {
        val desktopStore = store()
        val phoneStore = store()
        val desktop = cards(desktopStore)
        val phone = cards(phoneStore)
        val a = desktop.create("笔记", card("<p>原文</p>")).value
        var base = PersonalBaseline.from(phoneStore.snapshot())
        fun sync() {
            val merged = PersonalMerge.merge(base, desktopStore.snapshot(), phoneStore.snapshot())
            desktopStore.transaction { replace(merged) }
            phoneStore.transaction { replace(merged) }
            base = PersonalBaseline.from(merged)
        }
        sync()
        quick(desktop, "m1", change("add", "补一句", a), change("new", "新卡正文", "小卡"))
        val undo = QuickEdit.undo(desktop, "m1")!!
        assertEquals(desktop.cardBatchId(CardRepository.messageBatchKey("m1")), CardLinks.batchOf(undo))
        assertEquals(listOf(undo), desktop.availableUndos(listOf(undo)))
        assertEquals(listOf(undo), CardLinks.undosFromJson(CardLinks.undosJson(listOf(undo))))
        sync()
        val result = JSONObject(phone.undoCard(JSONObject().put("batchId", CardLinks.batchOf(undo)).toString()))
        assertEquals("undone", result.getString("status"))
        assertEquals(card("<p>原文</p>"), phone.document(a))
        assertNull(phone.resolve("小卡"))
        assertEquals("nothing is left to undo", emptyList<CardLinks.Undo>(), phone.availableUndos(listOf(undo)))
        sync()
        assertEquals(card("<p>原文</p>"), desktop.document(a))
    }

    @Test fun thePhoneOfflineConversationHasQuickEdit() {
        val access: ConversationCardAccess = cards()
        assertEquals(QuickEdit.NAME, access.quickEditTool("m1", null)!!.spec.name)
        assertNull(access.messageUndo("m1"))
    }
}
