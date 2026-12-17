package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.ConversationSummary
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.RecentTurns
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardRead
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardChanged
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardPathConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummarySessionContext
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ContextSummaryAdapterTest {
    @get:Rule val folder = TemporaryFolder()

    private fun SummaryCardStore.card(cardId: String): SummaryCard? = (read(cardId) as? SummaryCardRead.Found)?.card

    private class CardsFixture(val root: File) {
        val store = PersonalStore(JdbcLedger(File(root, "personal.sqlite3")))
        val cards = CardRepository(store, File(root, "cache"))
        val notifications = mutableListOf<String>()
        init { cards.onChange = { notifications += it } }
        fun create(path: String, content: String): String {
            val request = JSONObject().put("scope", cards.cardWriteScope())
                .put("operationId", UUID.randomUUID().toString()).put("action", "create")
                .put("path", path).put("content", CardRepositorySummaryCards.document(content))
                .put("rejectExistingPath", true)
            return JSONObject(cards.submitCardWrite(request.toString())).getString("cardId")
        }
        fun editor(id: String, action: String, content: String? = null): String {
            val snapshot = JSONObject(cards.cardEditorSnapshot(id))
            val request = JSONObject().put("scope", snapshot.getString("scope"))
                .put("operationId", UUID.randomUUID().toString()).put("action", action)
                .put("cardId", id).put("revision", snapshot.getString("revision"))
            if (content != null) request.put("content", content)
            return JSONObject(cards.submitCardWrite(request.toString())).getString("status")
        }
    }

    @Test fun summaryCardsCreateUpdateEditAndRecreateThroughTheNormalCardPath() {
        val fixture = CardsFixture(folder.newFolder())
        val summaryCards = CardRepositorySummaryCards(fixture.cards)
        val path = "助手记忆/主对话·abcdef"
        val first = summaryCards.write(null, path, "第一版\n- 偏好：简短回答\n- 进行中：工单 T-12")
        assertEquals("第一版\n- 偏好：简短回答\n- 进行中：工单 T-12", first.text)
        val stored = fixture.cards.resolve(path)
        assertNotNull(stored)
        assertEquals(first.id, stored!!.id.value)
        assertEquals("第一版\n- 偏好：简短回答\n- 进行中：工单 T-12", summaryCards.card(first.id)!!.text)
        assertTrue("the write used the normal card notification path", fixture.notifications.isNotEmpty())

        val second = summaryCards.write(first.id, path, "第二版")
        assertEquals("the same session rolls the same card", first.id, second.id)
        assertEquals(1, fixture.cards.list().size)
        assertEquals("第二版", summaryCards.card(first.id)!!.text)

        assertEquals("saved", fixture.editor(first.id, "save", "用户改写的摘要"))
        assertEquals("the person's edit is what reads back", "用户改写的摘要", summaryCards.card(first.id)!!.text)
        val third = summaryCards.write(first.id, path, "第三版")
        assertEquals(first.id, third.id)
        assertEquals("第三版", summaryCards.card(first.id)!!.text)

        assertEquals("deleted", fixture.editor(first.id, "delete"))
        assertEquals("a deleted card reads as absent", SummaryCardRead.Missing, summaryCards.read(first.id))
        val recreated = summaryCards.write(first.id, path, "重新生成的摘要")
        assertTrue("the next cut creates a new card after deletion", recreated.id != first.id)
        assertEquals(1, fixture.cards.list().size)
        assertEquals("重新生成的摘要", summaryCards.card(recreated.id)!!.text)
    }

    @Test fun summaryCardWriteRetriesWhenAConcurrentEditChangedTheVersion() {
        val fixture = CardsFixture(folder.newFolder())
        val summaryCards = CardRepositorySummaryCards(fixture.cards)
        val path = "助手记忆/并发"
        val created = summaryCards.write(null, path, "第一版")
        var raced = false
        summaryCards.beforeSubmit = {
            if (!raced) {
                raced = true
                assertEquals("saved", fixture.editor(created.id, "save", "并发修改"))
            }
        }
        val updated = summaryCards.write(created.id, path, "第二版")
        assertEquals(created.id, updated.id)
        assertEquals("第二版", summaryCards.card(created.id)!!.text)
        assertTrue(raced)
    }

    @Test fun summaryModelRunsOneZeroToolRequestAndClosesItsSession() {
        val messages = listOf(ChatMessage(Role.SYSTEM, "指示"), ChatMessage(Role.USER, "材料"))
        val seen = mutableListOf<ModelInput>()
        val closes = AtomicInteger()
        val model = RoleSummaryModel {
            object : ModelSession {
                override val binding = ModelBinding("deepseek", "deepseek-flash", "fixture")
                override fun negotiate(input: ModelInput): ModelPlan {
                    assertEquals(ToolRequirement.NONE, input.requirement)
                    assertTrue(input.tools.isEmpty())
                    return ModelPlan(ToolEnforcement.NONE)
                }
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    seen += input
                    emit(ChatStreamEvent.Content("摘要正文"))
                    emit(ChatStreamEvent.Finished("stop"))
                    emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() { closes.incrementAndGet() }
            }
        }
        val result = model.summarize(messages, com.mindtravel.reduction.runtime.api.CancelSignal())
        assertEquals("摘要正文", result)
        assertEquals(1, seen.size)
        assertEquals(messages, seen.single().messages)
        assertEquals(ToolRequirement.NONE, seen.single().requirement)
        assertTrue(seen.single().tools.isEmpty())
        assertEquals(1, closes.get())
    }

    @Test fun summaryModelReportsProviderFailureAndStillClosesItsSession() {
        val closes = AtomicInteger()
        val model = RoleSummaryModel {
            object : ModelSession {
                override val binding = ModelBinding("deepseek", "deepseek-flash", "fixture")
                override fun negotiate(input: ModelInput): ModelPlan = ModelPlan(ToolEnforcement.NONE)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    emit(ChatStreamEvent.Failure("boom"))
                }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() { closes.incrementAndGet() }
            }
        }
        try {
            model.summarize(listOf(ChatMessage(Role.USER, "x")), com.mindtravel.reduction.runtime.api.CancelSignal())
            fail("a failed summary stream must throw")
        } catch (failure: Exception) {
            assertTrue(failure is ModelFailure || failure.message?.contains("boom") == true)
        }
        assertEquals(1, closes.get())
    }
    @Test fun aSameNamedManualCardAndAnotherSessionsCardAreNeverTouchedByASummaryWrite() {
        val fixture = CardsFixture(folder.newFolder())
        val summaryCards = CardRepositorySummaryCards(fixture.cards)
        val path = "助手记忆/主对话·abcdef"
        val manualId = fixture.create(path, "用户手工写在助手记忆里的卡")
        val manualBefore = fixture.cards.readSnapshot(manualId)!!
        try {
            summaryCards.write(null, path, "本会话摘要")
            fail("a summary must not create over the person's card")
        } catch (expected: SummaryCardPathConflict) {
        }
        val manualAfter = fixture.cards.readSnapshot(manualId)!!
        assertEquals("the person's card text is byte-identical", manualBefore.text, manualAfter.text)
        assertEquals("the person's card revision is unchanged", manualBefore.revision, manualAfter.revision)
        val own = summaryCards.write(null, ConversationSummary.cardPath(
            com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo(
                "orchestrator-abcdef", "/isolated/workspace", "dsh-superagent orchestrator",
                com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole.orchestrator), 1),
            "本会话摘要")
        assertTrue(own.id != manualId)
        assertEquals("the session has its own card beside the person's", 2, fixture.cards.list().size)
        assertEquals(manualBefore.revision, fixture.cards.readSnapshot(manualId)!!.revision)

        val firstPath = "助手记忆/另一个同名会话·123456"
        val first = summaryCards.write(null, firstPath, "第一会话摘要")
        val firstBefore = fixture.cards.readSnapshot(first.id)!!
        try {
            summaryCards.write(null, firstPath, "第二会话摘要")
            fail("another session must not reuse or overwrite this session's card")
        } catch (expected: SummaryCardPathConflict) {
        }
        assertEquals(firstBefore.text, fixture.cards.readSnapshot(first.id)!!.text)
        assertEquals(firstBefore.revision, fixture.cards.readSnapshot(first.id)!!.revision)
        val second = summaryCards.write(null, "$firstPath·2", "第二会话摘要")
        assertTrue(first.id != second.id)
        assertEquals("第二会话摘要", summaryCards.card(second.id)!!.text)
        assertEquals("第一会话摘要", summaryCards.card(first.id)!!.text)
    }

    @Test fun aSummaryWriteWithAStaleRevisionLeavesThePersonsEditUntouched() {
        val fixture = CardsFixture(folder.newFolder())
        val summaryCards = CardRepositorySummaryCards(fixture.cards)
        val path = "助手记忆/版本"
        val created = summaryCards.write(null, path, "第一版")
        assertEquals("saved", fixture.editor(created.id, "save", "用户修改后的摘要"))
        try {
            summaryCards.write(created.id, path, "摘要覆盖", null, created.revision)
            fail("a stale revision must not overwrite the person's edit")
        } catch (expected: SummaryCardChanged) {
        }
        assertEquals("用户修改后的摘要", summaryCards.card(created.id)!!.text)
    }
    @Test fun aTransientCardReadFailureKeepsTheSessionSummaryAndRetriesLater() {
        val fixture = CardsFixture(folder.newFolder())
        val summaryCards = CardRepositorySummaryCards(fixture.cards)
        val path = "助手记忆/主对话·abcdef"
        val created = summaryCards.write(null, path, "已有摘要")
        val persisted = AtomicReference("""{"start":0,"cardId":"${created.id}","text":"已有摘要","revision":"${created.revision}"}""")
        val observed = CopyOnWriteArrayList<String>()
        val info = SessionInfo("orchestrator-abcdef", "/isolated/workspace",
            "dsh-superagent orchestrator", SessionRole.orchestrator)
        val context = SummarySessionContext(
            info = info, summarizer = SummaryModel { _, _ -> "新摘要" }, cards = summaryCards,
            window = RecentTurns(1_600, 800),
            loadState = { persisted.get() }, saveState = { persisted.set(it) },
            observe = { type, _ -> observed += type }, executor = Executor { it.run() }
        )
        fun hideDatabase() {
            for (suffix in listOf("", "-wal", "-shm")) {
                val source = File(fixture.root, "personal.sqlite3$suffix")
                if (source.exists()) source.renameTo(File(fixture.root, "personal.sqlite3$suffix.hidden"))
            }
            File(fixture.root, "personal.sqlite3").mkdir()
        }
        fun restoreDatabase() {
            File(fixture.root, "personal.sqlite3").delete()
            for (suffix in listOf("", "-wal", "-shm")) {
                val hidden = File(fixture.root, "personal.sqlite3$suffix.hidden")
                if (hidden.exists()) hidden.renameTo(File(fixture.root, "personal.sqlite3$suffix"))
            }
        }
        try {
            hideDatabase()
            val preface = context.preface(emptyList())
            assertNotNull("a read failure must not be treated as a deleted card", preface)
            assertTrue("the summary stays in the preface", preface!!.content!!.contains("已有摘要"))
            assertTrue("the read failure is logged", observed.contains("context.summary.card_failed"))
            val saved = JSONObject(persisted.get())
            assertEquals("the session keeps its card id", created.id, saved.getString("cardId"))
            assertEquals("the session keeps its summary text", "已有摘要", saved.getString("text"))
            restoreDatabase()
            assertEquals("saved", fixture.editor(created.id, "save", "用户改后的摘要"))
            val retried = context.preface(emptyList())
            assertTrue("a later retry picks up the person's edit", retried!!.content!!.contains("用户改后的摘要"))
            assertEquals("the card id is still remembered", created.id, JSONObject(persisted.get()).getString("cardId"))
        } finally {
            runCatching { restoreDatabase() }
            context.close()
        }
    }

    @Test fun summaryCredentialsAreFilteredWithModelSecretsBeforeTheCardWrite() {
        val fixture = CardsFixture(folder.newFolder())
        val summaryCards = CardRepositorySummaryCards(fixture.cards)
        val secrets = ModelSecrets()
        secrets.add("registered-api-key-123")
        val summarizer = SummaryModel { _, _ ->
            "摘要：key registered-api-key-123 password=hunter2 Bearer eyJhbGciOi sk-live-abcdef"
        }
        val info = SessionInfo("orchestrator-abcdef", "/isolated/workspace",
            "dsh-superagent orchestrator", SessionRole.orchestrator)
        val context = SummarySessionContext(
            info = info, summarizer = summarizer, cards = summaryCards,
            window = RecentTurns(600, 300),
            executor = java.util.concurrent.Executor { it.run() },
            redact = { text -> secrets.redact(text) }
        )
        try {
            val history = mutableListOf<ChatMessage>()
            for (n in 1..20) {
                history += ChatMessage(Role.USER, "u$n 请记住卡片名 计划卡$n 路径 /work/plan$n")
                history += ChatMessage(Role.ASSISTANT, "a$n 收到，已经完成第 $n 件")
                context.start(history)
                context.prepare(history)
                context.preface(history)
                if (fixture.cards.list().isNotEmpty()) break
            }
            val card = fixture.cards.list().single()
            val text = summaryCards.card(card.id)?.text.orEmpty()
            assertTrue("the card holds the filtered summary: $text", text.isNotEmpty())
            assertFalse("registered secret is filtered: $text", text.contains("registered-api-key-123"))
            assertFalse("password assignment is filtered: $text", text.contains("hunter2"))
            assertFalse("bearer token is filtered: $text", text.contains("eyJhbGciOi"))
            assertFalse("key pattern is filtered: $text", text.contains("sk-live-abcdef"))
            assertTrue("redaction marker is present: $text", text.contains("[redacted]"))
        } finally {
            context.close()
        }
    }
}
