package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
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
import java.util.concurrent.atomic.AtomicInteger

class ContextSummaryAdapterTest {
    @get:Rule val folder = TemporaryFolder()

    private class CardsFixture(root: File) {
        val store = PersonalStore(JdbcLedger(File(root, "personal.sqlite3")))
        val cards = CardRepository(store, File(root, "cache"))
        val notifications = mutableListOf<String>()
        init { cards.onChange = { notifications += it } }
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
        assertEquals("第一版\n- 偏好：简短回答\n- 进行中：工单 T-12", summaryCards.read(first.id, path)!!.text)
        assertTrue("the write used the normal card notification path", fixture.notifications.isNotEmpty())

        val second = summaryCards.write(first.id, path, "第二版")
        assertEquals("the same session rolls the same card", first.id, second.id)
        assertEquals(1, fixture.cards.list().size)
        assertEquals("第二版", summaryCards.read(first.id, path)!!.text)

        assertEquals("saved", fixture.editor(first.id, "save", "用户改写的摘要"))
        assertEquals("the person's edit is what reads back", "用户改写的摘要", summaryCards.read(first.id, path)!!.text)
        val third = summaryCards.write(first.id, path, "第三版")
        assertEquals(first.id, third.id)
        assertEquals("第三版", summaryCards.read(first.id, path)!!.text)

        assertEquals("deleted", fixture.editor(first.id, "delete"))
        assertNull("a deleted card reads as absent", summaryCards.read(first.id, path))
        val recreated = summaryCards.write(first.id, path, "重新生成的摘要")
        assertTrue("the next cut creates a new card after deletion", recreated.id != first.id)
        assertEquals(1, fixture.cards.list().size)
        assertEquals("重新生成的摘要", summaryCards.read(recreated.id, path)!!.text)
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
        assertEquals("第二版", summaryCards.read(created.id, path)!!.text)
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
}
