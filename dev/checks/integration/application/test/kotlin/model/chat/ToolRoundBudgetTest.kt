package com.mindtravel.reduction.model.chat

import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.feature.chat.model.ChatCallbacks
import com.mindtravel.reduction.feature.chat.model.ChatSession
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ToolRoundBudgetTest {
    private val request get() = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "Read materials")), emptyList())

    @Test fun constructorLimitStartsFreshOnEveryRunAndKeepsTheTrailingPauseCallback() {
        var requests = 0
        val model = gateway { _, emit ->
            if (requests++ % 2 == 0) throw NetworkException("fixture connection reset")
            emit(call("accepted"))
        }
        val pauses = mutableListOf<Long>()
        val chat = ChatSession(model, 1, { "" }, null, 2) { pauses += it }

        repeat(2) {
            val result = Result()
            chat.run(request, registry(), result)
            assertEquals(1, result.executions)
            assertTrue(result.finalRequests.single().tools.isEmpty())
        }
        assertEquals(4, requests)
        assertTrue(pauses.isNotEmpty())
    }

    @Test fun zeroConstructorLimitOffersAFinalRequestAndNegativeLimitIsInvalid() {
        val model = gateway { _, _ -> fail("The tool-enabled model should not run") }
        val result = Result()
        ChatSession(model, maxToolRounds = 0).run(request, registry(), result)
        assertTrue(result.finalRequests.single().tools.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { ChatSession(model, maxToolRounds = -1) }
    }

    @Test fun successivePagesShareBatchesAndOfferOneToolFreeFinalReply() {
        val budget = ToolRoundBudget(2)
        val tools = registry()
        var firstPageRequests = 0
        val first = ChatSession(gateway { _, emit ->
            if (++firstPageRequests == 1) {
                emit(call("first"))
                emit(call("also-first", index = 1))
            } else emit(ChatStreamEvent.Content("""{"_read":"file/0","offset":4000}"""))
        }, toolRoundBudget = budget)
        val firstPage = Result()
        first.run(request, tools, firstPage)
        assertEquals(2, firstPage.executions)
        assertTrue(firstPage.text.startsWith("""{"_read":"""))
        assertEquals(1, budget.remaining)

        var laterPageRequests = 0
        val later = ChatSession(gateway { _, emit ->
            laterPageRequests++
            emit(call("later"))
        }, toolRoundBudget = budget)
        val lastPage = Result()
        later.run(request.copy(requireTool = true), tools, lastPage)
        assertEquals(1, lastPage.executions)
        assertEquals(0, budget.remaining)
        val finalRequest = lastPage.finalRequests.single()
        assertTrue(finalRequest.tools.isEmpty())
        assertFalse(finalRequest.requireTool)
        assertEquals("later", finalRequest.messages.last().toolCallId)

        val duplicate = Result()
        later.run(request, tools, duplicate)
        assertEquals(1, laterPageRequests)
        assertEquals(1, duplicate.limitNotices)
        assertTrue(duplicate.finalRequests.isEmpty())
    }

    @Test fun retryingAPartialStreamConsumesOnlyTheCompletedBatch() {
        val budget = ToolRoundBudget(1)
        var requests = 0
        val session = ChatSession(gateway { _, emit ->
            if (++requests == 1) {
                emit(call("interrupted"))
                throw NetworkException("fixture connection reset")
            }
            assertEquals(1, budget.remaining)
            emit(call("accepted"))
        }, pause = {}, toolRoundBudget = budget)
        val result = Result()
        session.run(request, registry(), result)
        assertEquals(2, requests)
        assertEquals(1, result.executions)
        assertEquals(0, budget.remaining)
        assertEquals("accepted", result.finalRequests.single().messages.last().toolCallId)
    }

    @Test fun deterministicStepsCanUseTheWholeBudgetBeforeTheModelStarts() {
        val budget = ToolRoundBudget()
        assertEquals(24, ToolRoundBudget.WORKSPACE_LIMIT)
        repeat(ToolRoundBudget.WORKSPACE_LIMIT) { assertTrue(budget.trySpendRound()) }
        assertFalse(budget.trySpendRound())

        val input = request.copy(messages = listOf(ChatMessage(Role.USER,
            """{"harnessToolResult":["last step receipt"]}""")))
        val result = Result()
        ChatSession(gateway { _, _ -> fail("A tool-enabled request was sent") }, toolRoundBudget = budget)
            .run(input, registry(), result)
        val finalRequest = result.finalRequests.single()
        assertTrue(finalRequest.tools.isEmpty())
        assertEquals(input.messages, finalRequest.messages)
        assertEquals(0, result.executions)
    }

    @Test fun textAndRejectedCallsDoNotConsumeTheBudget() {
        val budget = ToolRoundBudget(1)
        val empty = ToolRegistry(emptyList())
        val text = Result()
        ChatSession(gateway { outgoing, emit ->
            assertTrue(outgoing.tools.isEmpty())
            emit(ChatStreamEvent.Content("Only text"))
        }, toolRoundBudget = budget).run(request, empty, text)
        assertEquals("Only text", text.text)
        assertEquals(1, budget.remaining)

        val attempted = ChatSession(gateway { _, emit -> emit(call("unexpected")) }, toolRoundBudget = budget)
        val emptyRejected = Result()
        attempted.run(request, empty, emptyRejected)
        assertTrue(emptyRejected.failure.contains("零工具"))
        val gateRejected = object : Result() { override fun beforeToolExecution() = false }
        attempted.run(request, registry { fail("Blocked tool executed") }, gateRejected)
        assertTrue(gateRejected.failure.isNotEmpty())
        assertEquals(1, budget.remaining)
    }

    @Test fun cancellationKeepsOnlyBatchesThatBeganExecuting() {
        val budget = ToolRoundBudget(1)
        val session = ChatSession(gateway { _, emit ->
            emit(call("first"))
            emit(call("second", index = 1))
        }, toolRoundBudget = budget)
        val early = request
        assertThrows(CancellationException::class.java) {
            session.run(early, registry { fail("Cancelled tool executed") }, object : Result() {
                override fun beforeToolExecution(): Boolean {
                    early.cancellation.cancel()
                    return true
                }
            })
        }
        assertEquals(1, budget.remaining)

        val late = request
        var executions = 0
        val result = Result()
        assertThrows(CancellationException::class.java) {
            session.run(late, registry { executions++; late.cancellation.cancel() }, result)
        }
        assertEquals(1, executions)
        assertEquals(0, budget.remaining)
        assertTrue(result.finalRequests.isEmpty())
    }

    @Test fun oneAttemptRejectsConcurrentSessionsWhileAnotherAttemptCanRun() {
        val budget = ToolRoundBudget(1)
        val entered = CountDownLatch(1)
        val unlocked = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit {
                ChatSession(gateway { _, emit ->
                    entered.countDown()
                    check(unlocked.await(10, TimeUnit.SECONDS))
                    emit(call("first"))
                }, toolRoundBudget = budget).run(request, registry(), Result())
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val another = gateway { _, emit -> emit(call("independent")) }
            assertThrows(IllegalStateException::class.java) {
                ChatSession(another, toolRoundBudget = budget).run(request, registry(), Result())
            }
            assertThrows(IllegalStateException::class.java) { budget.trySpendRound() }
            val independent = Result()
            ChatSession(another, toolRoundBudget = ToolRoundBudget(1)).run(request, registry(), independent)
            assertEquals(1, independent.executions)
            assertEquals(1, budget.remaining)
            unlocked.countDown()
            first.get(10, TimeUnit.SECONDS)
            assertEquals(0, budget.remaining)
        } finally {
            unlocked.countDown()
            pool.shutdownNow()
        }
    }

    private fun gateway(reply: (ChatRequest, (ChatStreamEvent) -> Unit) -> Unit) = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            var finished = false
            var tools = false
            reply(request) { event ->
                if (event is ChatStreamEvent.Finished) finished = true
                if (event is ChatStreamEvent.ToolCallDelta) tools = true
                onEvent(event)
            }
            if (!finished) onEvent(ChatStreamEvent.Finished(if (tools) "tool_calls" else "stop"))
            onEvent(ChatStreamEvent.Done)
        }
    }

    private fun call(id: String, index: Int = 0) = ChatStreamEvent.ToolCallDelta(index, id, "lookup", "{\"summary\":\"Read fixture\"}")

    private fun registry(action: () -> Unit = {}) = ToolRegistry(listOf(object : ChatTool {
        override val spec = ToolSpec("lookup", "Lookup", emptyList())
        override fun execute(argumentsJson: String): String {
            action()
            return "material"
        }
    }))

    private open class Result : ChatCallbacks {
        var executions = 0
        var text = ""
        var failure = ""
        var limitNotices = 0
        val finalRequests = mutableListOf<ChatRequest>()

        override fun onToken(text: String) {}
        override fun onCompleted(text: String) { this.text = text }
        override fun onFailed(message: String) { failure = message }
        override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) {}
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) { executions++ }
        override fun onToolLimit(message: String) { limitNotices++ }
        override fun onToolLimit(message: String, finalRequest: ChatRequest) { finalRequests += finalRequest }
    }
}
