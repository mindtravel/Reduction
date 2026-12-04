package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository

import com.mindtravel.reduction.checks.application.blockPersonalWrites
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.checks.application.testLibrary
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HistoryDiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun historyCommitSurvivesMissingAppendAndRestartPublishesItOnce() = recover(false)
    @Test fun appendBeforeOutboxAcknowledgementDoesNotDuplicateTheEvent() = recover(true)

    private fun recover(alreadyAppended: Boolean) {
        val root = temporary.newFolder()
        val store = testLibrary(root)
        var available: DiagnosticLog? = null
        val repository = HistoryRepository(store, File(root, "checkpoint")) { available }
        DiagnosticLog(File(root, "diagnostics"), build = "fixture").use { log ->
            val conversationId = repository.diagnosticConversationId()
            val context = log.span("origin", "conversation", JSONObject().put("conversationId", conversationId)
                .put("originMessageId", "origin").put("messageId", "origin").put("inputAttemptId", "stored-input-attempt"))
            val prepared = context.prepare("conversation.input.persisted", JSONObject().put("messageId", "origin")
                .put("text", "保存后不能重做").put("attachments", JSONArray()), "ok")
            val writer = repository.load { }
            assertEquals(HistoryRepository.SaveResult.SAVED, writer.save(HistoryRepository.Snapshot(
                listOf(HistoryRepository.Entry("origin", "user", "保存后不能重做", 1)), 0, emptySet()), false, listOf(prepared)))
            assertEquals("保存后不能重做", store.transaction { message(MessageId("origin"))!!.content })
            assertEquals(1, repository.pendingDiagnosticEvents().size)
            assertEquals(0, log.readTrace("origin").length())
            if (alreadyAppended) assertNotNull(log.publish(prepared))
            available = log
            val reopened = HistoryRepository(testLibrary(root), File(root, "checkpoint")) { log }
            reopened.load { assertEquals("origin", it.entries.single().id) }
            assertTrue(reopened.pendingDiagnosticEvents().isEmpty())
            assertEquals(1, log.readTrace("origin").length())
            assertEquals(0, reopened.drainDiagnostics())
            val request = JSONObject().put("eventId", prepared.getString("eventId"))
                .put("eventType", "conversation.input.persisted").put("dataRef", prepared.getJSONObject("dataRef"))
                .put("record", log.readTrace("origin").getJSONObject(0))
            assertTrue(reopened.diagnosticEvidence(request).getBoolean("verified"))
            val wrongSubject = JSONObject(request.toString())
            wrongSubject.getJSONObject("record").getJSONObject("businessRefs").put("originMessageId", "another-origin")
            assertFalse(reopened.diagnosticEvidence(wrongSubject).getBoolean("verified"))
            request.put("dataRef", JSONObject(prepared.getJSONObject("dataRef").toString()).put("sha256", "0".repeat(64)))
            assertFalse(reopened.diagnosticEvidence(request).getBoolean("verified"))
            assertEquals(conversationId, reopened.diagnosticConversationId())
        }
    }

    @Test fun failedHistoryTransactionDoesNotPublishOrQueueACommit() {
        val root = temporary.newFolder()
        val store = testLibrary(root)
        val repository = HistoryRepository(store, File(root, "checkpoint")) { null }
        DiagnosticLog(File(root, "diagnostics")).use { log ->
            val context = log.span("rejected", "conversation", JSONObject().put("conversationId", repository.diagnosticConversationId())
                .put("originMessageId", "rejected").put("messageId", "rejected").put("inputAttemptId", "rejected-input-attempt"))
            val prepared = context.prepare("conversation.input.persisted", JSONObject().put("messageId", "rejected")
                .put("text", "must not commit").put("attachments", JSONArray()), "ok")
            val writer = repository.load { }
            blockPersonalWrites(root, "content_parts").use {
                assertEquals(HistoryRepository.SaveResult.FAILED, writer.save(HistoryRepository.Snapshot(
                    listOf(HistoryRepository.Entry("rejected", "user", "must not commit", 1)), 0, emptySet()), false, listOf(prepared)))
            }
            assertNull(store.transaction { message(MessageId("rejected")) })
            assertTrue(repository.pendingDiagnosticEvents().isEmpty())
            assertEquals(0, repository.drainDiagnostics(log))
            assertEquals(0, log.readTrace("rejected").length())
        }
    }
}
