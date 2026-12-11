package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

class BetaConversationEngineTest {
    @get:Rule val folder = TemporaryFolder()
    private val master = "orchestrator-test"

    private class FakeSessions(private val masterId: String) : WorkerSessions {
        var listener: NativeSessionListener? = null
        var promptedId: String? = null
        var promptedText: String? = null
        var promptedMode: DeliveryMode? = null
        var cancels = 0
        var respond: (NativeSessionListener) -> Unit = {}

        override fun prompt(sessionId: String, requestId: String, text: String, mode: DeliveryMode,
                            authorize: () -> Unit, accepted: () -> Unit): CompletionStage<Unit> {
            promptedId = requestId
            promptedText = text
            promptedMode = mode
            respond(requireNotNull(listener))
            return CompletableFuture.completedFuture(Unit)
        }

        override fun subscribe(listener: NativeSessionListener): AutoCloseable {
            this.listener = listener
            return AutoCloseable { if (this.listener === listener) this.listener = null }
        }

        override fun ensure(info: SessionInfo): CompletionStage<Unit> = error("ensure is not used")
        override fun holds(sessionId: String, requestId: String): CompletionStage<Boolean> = error("holds is not used")
        override fun promptedId(requestId: String): String = "message-$requestId"
        override fun removePending(sessionId: String, messageId: String): CompletionStage<Unit> = error("removePending is not used")
        override fun exists(sessionId: String): Boolean = error("exists is not used")
        override fun running(sessionId: String): Boolean = error("running is not used")
        override fun cancel(sessionId: String, keepInbox: Boolean) { cancels++ }
        override fun whenIdle(sessionId: String): CompletionStage<Unit> = error("whenIdle is not used")
        override fun lastAssistantText(sessionId: String): String = error("lastAssistantText is not used")
        override fun resume(sessionId: String): CompletionStage<Unit> = error("resume is not used")
    }

    private class RecordingCallbacks : ChatCallbacks {
        val completed = mutableListOf<String>()
        val failed = mutableListOf<String>()
        override fun onToken(text: String) = Unit
        override fun onToolStarted(name: String, summary: String, arguments: String) = Unit
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) = Unit
        override fun onCompleted(text: String) { completed += text }
        override fun onFailed(message: String) { failed += message }
    }

    private fun request(turnId: String = "turn-9", text: String = "请读一下这张卡") =
        ChatRequest("", "test", listOf(ChatMessage(Role.USER, "旧的用户消息"), ChatMessage(Role.USER, text)),
            emptyList(), turnId = turnId)

    @Test fun oneOutputBecomesTheCompletedAnswerExactlyAsSubmitted() {
        val sessions = FakeSessions(master)
        val submitted = StructuredReply("摘要。", "摘要。", "正文。")
        sessions.respond = { it.output(master, submitted.toJson().toString()) }
        val callbacks = RecordingCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(listOf(submitted.toJson().toString()), callbacks.completed)
        assertEquals(emptyList<String>(), callbacks.failed)
        assertEquals("turn-9", sessions.promptedId)
        assertEquals("请读一下这张卡", sessions.promptedText)
        assertEquals(DeliveryMode.Steer, sessions.promptedMode)
    }

    @Test fun idleWithoutOutputFailsOnce() {
        val sessions = FakeSessions(master)
        sessions.respond = { it.idle(master, false) }
        val callbacks = RecordingCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(emptyList<String>(), callbacks.completed)
        assertEquals(1, callbacks.failed.size)
    }

    @Test fun anErrorFailsWithTheSessionMessage() {
        val sessions = FakeSessions(master)
        sessions.respond = { it.error(master, IllegalStateException("模型掉线")) }
        val callbacks = RecordingCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(emptyList<String>(), callbacks.completed)
        assertTrue(callbacks.failed.single().contains("模型掉线"))
    }

    @Test fun aSilentMasterFailsWithinTheBoundAndTheNextTurnStillRuns() {
        val sessions = FakeSessions(master)
        val submitted = StructuredReply("摘要。", "摘要。", "正文。")
        var calls = 0
        sessions.respond = { listener ->
            calls++
            if (calls > 1) listener.output(master, submitted.toJson().toString())
        }
        val callbacks = RecordingCallbacks()
        val engine = BetaConversationEngine(turnTimeoutMs = 150L) { BetaConversationRuntime(master, sessions) }

        engine.run(request("turn-1", "第一条"), ToolRegistry(emptyList()), callbacks)
        assertEquals(listOf(BetaConversationEngine.NO_RESULT), callbacks.failed)
        assertTrue("a timed-out master must be cancelled to release the next message", sessions.cancels >= 1)

        engine.run(request("turn-2", "第二条"), ToolRegistry(emptyList()), callbacks)
        assertEquals(listOf(submitted.toJson().toString()), callbacks.completed)
    }

    @Test fun outputAndIdleAndErrorStillProduceOneTerminalCallback() {
        val sessions = FakeSessions(master)
        val submitted = JSONObject().put(StructuredReply.SUMMARY, "摘要。").put(StructuredReply.SPOKEN, "摘要。").put(StructuredReply.FULL, "正文。").toString()
        sessions.respond = {
            it.output(master, submitted)
            it.idle(master, false)
            it.error(master, IllegalStateException("迟到"))
        }
        val callbacks = RecordingCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(listOf(submitted), callbacks.completed)
        assertEquals(emptyList<String>(), callbacks.failed)
    }

    @Test fun inboxAppendFailureFallsBackToTextAndLeavesADiagnosticRecord() {
        val log = DiagnosticLog(folder.newFolder("diagnostics"), "engine-test", freeSpace = { Long.MAX_VALUE })
        SessionInbox(JdbcSqliteDatabase(File(folder.newFolder("sessions"), "sessions.sqlite"))).use { inbox ->
            val sessions = FakeSessions(master)
            sessions.respond = { it.output(master, "纯文本也收到了") }
            val callbacks = RecordingCallbacks()
            val engine = BetaConversationEngine(diagnostics = log) {
                // No master session was ensured, so appending the picture message is refused.
                BetaConversationRuntime(master, sessions, inbox = inbox)
            }
            val image = ChatImage("shot.png", "image/png", "Zml4dHVyZQ==")
            val withPicture = ChatRequest("", "test",
                listOf(ChatMessage(Role.USER, "请按这张图整理", images = listOf(image))),
                emptyList(), turnId = "turn-image")
            engine.run(withPicture, ToolRegistry(emptyList()), callbacks)

            assertEquals(listOf("纯文本也收到了"), callbacks.completed)
            assertEquals("请按这张图整理", sessions.promptedText)

            val events = log.traceIds().flatMap { trace ->
                val rows = log.readTrace(trace)
                (0 until rows.length()).map { rows.getJSONObject(it) }
            }
            val fallback = events.single { it.getString("eventType") == "conversation.image.fallback" }
            assertEquals("superagent-beta-conversation-" + master, fallback.getString("traceId"))
            assertEquals("incomplete", fallback.getString("outcome"))
            val data = JSONObject(log.readEvidence(fallback.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertEquals(master, data.getString("sessionId"))
            assertTrue("the record must say why the text path was used: " + data,
                data.getString("reason").startsWith("inbox_rejected:") && data.getString("reason").contains("Session not found"))
        }
    }
}
