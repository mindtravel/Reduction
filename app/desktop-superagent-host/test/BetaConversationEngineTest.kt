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
import com.mindtravel.reduction.runtime.chat.TestChatCallbacks
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        var promptResult: () -> CompletionStage<Unit> = { CompletableFuture.completedFuture(Unit) }
        var holdsResult: ((String) -> Boolean)? = null
        var holdsFailure: Throwable? = null
        var resumeResult: () -> CompletionStage<Unit> = { CompletableFuture.completedFuture(Unit) }
        var resumes = 0

        override fun prompt(sessionId: String, requestId: String, text: String, mode: DeliveryMode,
                            authorize: () -> Unit, accepted: () -> Unit): CompletionStage<Unit> {
            promptedId = requestId
            promptedText = text
            promptedMode = mode
            respond(requireNotNull(listener))
            return promptResult()
        }

        override fun subscribe(listener: NativeSessionListener): AutoCloseable {
            this.listener = listener
            return AutoCloseable { if (this.listener === listener) this.listener = null }
        }

        override fun ensure(info: SessionInfo): CompletionStage<Unit> = error("ensure is not used")
        override fun holds(sessionId: String, requestId: String): CompletionStage<Boolean> {
            holdsFailure?.let { return CompletableFuture.failedFuture(it) }
            val check = holdsResult
            return CompletableFuture.completedFuture(check?.invoke(requestId) ?: (requestId == promptedId))
        }
        override fun promptedId(requestId: String): String = "message-$requestId"
        override fun removePending(sessionId: String, messageId: String): CompletionStage<Unit> = error("removePending is not used")
        override fun exists(sessionId: String): Boolean = error("exists is not used")
        override fun running(sessionId: String): Boolean = error("running is not used")
        override fun cancel(sessionId: String, keepInbox: Boolean) { cancels++ }
        override fun whenIdle(sessionId: String): CompletionStage<Unit> = error("whenIdle is not used")
        override fun lastAssistantText(sessionId: String): String = error("lastAssistantText is not used")
        override fun resume(sessionId: String): CompletionStage<Unit> { resumes++; return resumeResult() }
    }

    private fun request(turnId: String = "turn-9", text: String = "请读一下这张卡") =
        ChatRequest("", "test", listOf(ChatMessage(Role.USER, "旧的用户消息"), ChatMessage(Role.USER, text)),
            emptyList(), turnId = turnId)

    @Test fun oneOutputBecomesTheCompletedAnswerExactlyAsSubmitted() {
        val sessions = FakeSessions(master)
        val submitted = StructuredReply("摘要。", "摘要。", "正文。")
        sessions.respond = { it.output(master, submitted.toJson().toString()) }
        val callbacks = TestChatCallbacks()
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
        val callbacks = TestChatCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(emptyList<String>(), callbacks.completed)
        assertEquals(1, callbacks.failed.size)
    }

    @Test fun anErrorFailsWithTheSessionMessage() {
        val sessions = FakeSessions(master)
        sessions.respond = { it.error(master, IllegalStateException("模型掉线")) }
        val callbacks = TestChatCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(emptyList<String>(), callbacks.completed)
        assertTrue(callbacks.failed.single().contains("模型掉线"))
    }

    @Test fun outputAndIdleAndErrorStillProduceOneTerminalCallback() {
        val sessions = FakeSessions(master)
        val submitted = JSONObject().put(StructuredReply.SUMMARY, "摘要。").put(StructuredReply.SPOKEN, "摘要。").put(StructuredReply.FULL, "正文。").toString()
        sessions.respond = {
            it.output(master, submitted)
            it.idle(master, false)
            it.error(master, IllegalStateException("迟到"))
        }
        val callbacks = TestChatCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(listOf(submitted), callbacks.completed)
        assertEquals(emptyList<String>(), callbacks.failed)
    }

    @Test(timeout = 5000) fun failedDeliveryFutureDoesNotCompleteTheTurn() {
        val sessions = FakeSessions(master)
        sessions.holdsResult = { false }
        sessions.promptResult = { CompletableFuture.failedFuture(IllegalStateException("投递失败")) }
        val callbacks = TestChatCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(emptyList<String>(), callbacks.completed)
        assertTrue(callbacks.failed.single().contains("投递失败"))
        assertEquals(0, sessions.resumes)
    }

    @Test(timeout = 5000) fun deliveryFutureThatFailsLaterDoesNotCompleteTheTurn() {
        val sessions = FakeSessions(master)
        val delivery = CompletableFuture<Unit>()
        sessions.holdsResult = { false }
        sessions.promptResult = { delivery }
        sessions.respond = { it.output(master, StructuredReply("摘要。", "摘要。", "正文。").toJson().toString()) }
        val thread = Thread { Thread.sleep(80); delivery.completeExceptionally(IllegalStateException("稍后失败")) }
        thread.start()
        val callbacks = TestChatCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        thread.join()
        assertEquals(emptyList<String>(), callbacks.completed)
        assertTrue(callbacks.failed.single().contains("稍后失败"))
        assertEquals(0, sessions.resumes)
    }

    @Test(timeout = 5000) fun storedDeliveryWithFailedWakeIsStillAcceptedByResumingTheSession() {
        val sessions = FakeSessions(master)
        val submitted = StructuredReply("摘要。", "摘要。", "正文。")
        sessions.holdsResult = { true }
        sessions.promptResult = { CompletableFuture.failedFuture(IllegalStateException("唤醒失败")) }
        sessions.respond = { it.output(master, submitted.toJson().toString()) }
        val callbacks = TestChatCallbacks()
        BetaConversationEngine { BetaConversationRuntime(master, sessions) }
            .run(request(), ToolRegistry(emptyList()), callbacks)
        assertEquals(listOf(submitted.toJson().toString()), callbacks.completed)
        assertEquals(emptyList<String>(), callbacks.failed)
        assertEquals("a stored delivery only needs its wake restored", 1, sessions.resumes)
    }

    @Test fun inboxAppendFailureStopsBeforeTextAndLeavesADiagnosticRecord() {
        val log = DiagnosticLog(folder.newFolder("diagnostics"), "engine-test", freeSpace = { Long.MAX_VALUE })
        SessionInbox(JdbcSqliteDatabase(File(folder.newFolder("sessions"), "sessions.sqlite"))).use { inbox ->
            val sessions = FakeSessions(master)
            sessions.respond = { it.output(master, "纯文本也收到了") }
            val callbacks = TestChatCallbacks()
            val engine = BetaConversationEngine(diagnostics = log) {
                // No master session was ensured, so appending the picture message is refused.
                BetaConversationRuntime(master, sessions, inbox = inbox)
            }
            val image = ChatImage("shot.png", "image/png", "Zml4dHVyZQ==")
            val withPicture = ChatRequest("", "test",
                listOf(ChatMessage(Role.USER, "请按这张图整理", images = listOf(image))),
                emptyList(), turnId = "turn-image")
            engine.run(withPicture, ToolRegistry(emptyList()), callbacks)

            assertTrue("model-modalities.md IO04",callbacks.completed.isEmpty())
            assertEquals(null,sessions.promptedText)
            assertTrue(callbacks.failed.single().contains("图片"))
            assertEquals(image,withPicture.messages.single().images.single())

            val events = log.traceIds().flatMap { trace ->
                val rows = log.readTrace(trace)
                (0 until rows.length()).map { rows.getJSONObject(it) }
            }
            val fallback = events.single { it.getString("eventType") == "conversation.image.rejected" }
            assertEquals("superagent-beta-conversation-" + master, fallback.getString("traceId"))
            assertEquals("incomplete", fallback.getString("outcome"))
            val data = JSONObject(log.readEvidence(fallback.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertEquals(master, data.getString("sessionId"))
            assertTrue("the record must say why the image request stopped: " + data,
                data.getString("reason").startsWith("inbox_rejected:") && data.getString("reason").contains("Session not found"))
        }
    }
}
