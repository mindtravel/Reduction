package com.mindtravel.reduction.checks.application.model.chat

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.NodeReview
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.WorkspaceNodeAttempt
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ToolContinuationTest {
    private val request get() = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "Read materials")), emptyList())

    @Test fun actualToolBatchesContinuePastFortyUntilTheModelReturns() {
        var effects = 0
        var requests = 0
        val model = gateway { outgoing, emit ->
            requests++
            assertTrue(outgoing.tools.any { it.name == "lookup" })
            assertEquals(effects, outgoing.messages.count { it.role == Role.TOOL })
            if (effects < 40) emit(call("call-" + effects))
            else emit(ChatStreamEvent.Content("Delivered using forty receipts"))
        }
        val result = Result()
        ChatSession(model).run(request, registry { effects++ }, result)
        assertEquals(40, effects)
        assertEquals(40, result.executions)
        assertEquals(41, requests)
        assertEquals("Delivered using forty receipts", result.text)
    }

    @Test fun materialPagesKeepActualPriorReceiptsAndCanExecuteFortyMoreBatches() {
        var page = 0
        var inPage = 0
        var effects = 0
        var last: ChatRequest? = null
        WorkspaceNodeAttempt().use { attempt ->
            repeat(2) {
                inPage = 0
                val result = attempt.runPage(request, registry { effects++ }, true, {}, { NodeReview() }) { outgoing ->
                    last = outgoing
                    assertEquals(effects, outgoing.messages.count { it.role == Role.TOOL })
                    events {
                        if (inPage++ < 30) it(call("page-" + page + "-call-" + inPage))
                        else it(ChatStreamEvent.Content(if (page == 0) """{"_read":"file/0","offset":4000}""" else "Final delivery"))
                    }
                }
                if (page == 0) assertNotNull(result.pageRequest)
                else { assertEquals("returned", result.stopReason); assertEquals("Final delivery", result.text) }
                page++
            }
        }
        assertEquals(60, effects)
        assertEquals(60, last!!.messages.count { it.role == Role.TOOL })
        assertEquals(60, last!!.messages.filter { it.role == Role.TOOL }.map { it.toolCallId }.toSet().size)
    }

    @Test fun retryingAPartialStreamNeverReplaysItsUncommittedToolCall() {
        var requests = 0
        var effects = 0
        val pauses = mutableListOf<Long>()
        val model = gateway { outgoing, emit ->
            when (++requests) {
                1 -> { emit(call("interrupted")); throw NetworkException("fixture reset") }
                2 -> emit(call("accepted"))
                3 -> {
                    assertEquals("accepted", outgoing.messages.last().toolCallId)
                    assertEquals("material", outgoing.messages.last().content)
                    emit(ChatStreamEvent.Content("done"))
                }
                else -> error("Unexpected retry")
            }
        }
        val result = Result()
        ChatSession(model, networkAttempts = 2) { pauses += it }.run(request, registry { effects++ }, result)
        assertEquals(3, requests); assertEquals(1, effects); assertEquals(1, result.executions)
        assertEquals("done", result.text); assertTrue(pauses.isNotEmpty())
    }

    @Test fun cancellationAfterFortyEffectsStopsBeforeAnotherModelRequest() {
        var effects = 0
        var requests = 0
        val signal = CancelSignal()
        val model = gateway { _, emit -> requests++; emit(call("call-" + requests)) }
        val result = object : Result() {
            override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) {
                super.onToolFinished(name, durationMs, success, result)
                if (effects == 40) signal.cancel()
            }
        }
        assertThrows(CancellationException::class.java) {
            ChatSession(model).run(request.copy(cancellation = signal), registry { effects++ }, result)
        }
        assertEquals(40, effects); assertEquals(40, requests)
    }

    @Test fun authorizationRefusalAfterFortyEffectsDoesNotStartTheNextTool() {
        var effects = 0
        var requests = 0
        val result = object : Result() { override fun beforeToolExecution() = effects < 40 }
        ChatSession(gateway { _, emit -> emit(call("call-" + ++requests)) })
            .run(request, registry { effects++ }, result)
        assertEquals(40, effects); assertEquals(41, requests)
        assertTrue(result.failure.isNotEmpty())
    }

    @Test fun emptyAndRejectedToolsStillHaveNoEffects() {
        val text = Result()
        ChatSession(gateway { outgoing, emit ->
            assertTrue(outgoing.tools.isEmpty()); emit(ChatStreamEvent.Content("Only text"))
        }).run(request, ToolRegistry(emptyList()), text)
        assertEquals("Only text", text.text)
        val rejected = Result()
        ChatSession(gateway { _, emit -> emit(call("unexpected")) })
            .run(request, ToolRegistry(emptyList()), rejected)
        assertTrue(rejected.failure.isNotEmpty()); assertEquals(0, rejected.executions)
    }

    @Test fun aRepeatedCallIdFromAnEarlierPageCannotRepeatItsEffect() {
        var effects = 0
        var requests = 0
        WorkspaceNodeAttempt().use { attempt ->
            val first = attempt.runPage(request, registry { effects++ }, true, {}, { NodeReview() }) {
                events { emit -> if (++requests == 1) emit(call("once")) else emit(ChatStreamEvent.Content("""{"_read":"file/0","offset":4000}""")) }
            }
            assertNotNull(first.pageRequest)
            val second = attempt.runPage(request, registry { effects++ }, true, {}, { NodeReview() }) {
                events { emit -> emit(call("once")) }
            }
            assertEquals("failed", second.stopReason)
        }
        assertEquals(1, effects)
    }

    @Test fun aNodeAttemptRejectsConcurrentPagesWithoutBlockingAnotherAttempt() {
        val entered = CountDownLatch(1)
        val unlocked = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        WorkspaceNodeAttempt().use { shared ->
            try {
                val first = pool.submit {
                    shared.runPage(request, registry(), false, {}, { NodeReview() }) {
                        entered.countDown()
                        check(unlocked.await(10, TimeUnit.SECONDS))
                        events { emit -> emit(ChatStreamEvent.Content("first")) }
                    }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                assertThrows(IllegalStateException::class.java) {
                    shared.runPage(request, registry { fail("Concurrent effect") }, false, {}, { NodeReview() }) { error("Concurrent request") }
                }
                WorkspaceNodeAttempt().use { independent ->
                    val result = independent.runPage(request, registry(), false, {}, { NodeReview() }) {
                        events { emit -> emit(ChatStreamEvent.Content("independent")) }
                    }
                    assertEquals("independent", result.text)
                }
                unlocked.countDown(); first.get(10, TimeUnit.SECONDS)
            } finally { unlocked.countDown(); pool.shutdownNow() }
        }
    }

    private fun events(reply: ((ChatStreamEvent) -> Unit) -> Unit): List<ChatStreamEvent> {
        val result = mutableListOf<ChatStreamEvent>()
        reply { result += it }
        if (result.none { it is ChatStreamEvent.Finished })
            result += ChatStreamEvent.Finished(if (result.any { it is ChatStreamEvent.ToolCallDelta }) "tool_calls" else "stop")
        result += ChatStreamEvent.Done
        return result
    }
    private fun gateway(reply: (ChatRequest, (ChatStreamEvent) -> Unit) -> Unit) = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            var finished = false
            var tools = false
            reply(request) {
                if (it is ChatStreamEvent.Finished) finished = true
                if (it is ChatStreamEvent.ToolCallDelta) tools = true
                onEvent(it)
            }
            if (!finished) onEvent(ChatStreamEvent.Finished(if (tools) "tool_calls" else "stop"))
            onEvent(ChatStreamEvent.Done)
        }
    }
    private fun call(id: String) = ChatStreamEvent.ToolCallDelta(0, id, "lookup", """{"summary":"Read fixture"}""")
    private fun registry(action: () -> Unit = {}) = ToolRegistry(listOf(object : ChatTool {
        override val spec = ToolSpec("lookup", "Lookup", emptyList())
        override fun execute(argumentsJson: String): String { action(); return "material" }
    }))
    private open class Result : ChatCallbacks {
        var executions = 0
        var text = ""
        var failure = ""
        override fun onToken(text: String) {}
        override fun onCompleted(text: String) { this.text = text }
        override fun onFailed(message: String) { failure = message }
        override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) {}
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) { executions++ }
    }
}
