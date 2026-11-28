package com.mindtravel.reduction.harness.loop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.model.chat.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class ModelLoopTest {
    private val tool = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"lookup","parameters":{"type":"object","properties":{"topic":{"type":"string","enum":["one","two"]},"nested":{"type":"object","properties":{"count":{"type":"integer","minimum":1}},"required":["count"],"additionalProperties":false}},"required":["topic"],"additionalProperties":false}}"""))
    private fun input(requirement: ToolRequirement = ToolRequirement.AUTO, signal: CancelSignal = CancelSignal()) =
        ModelInput(listOf(ChatMessage(Role.USER, "synthetic question")), listOf(tool), requirement = requirement, cancellation = signal)
    private class Session(private val reply: (ModelInput, (ChatStreamEvent) -> Unit) -> Unit) : ModelSession {
        override val binding = ModelBinding("fixture", "fixture", "fixture")
        var closes = 0
        override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.HOST_VALIDATED)
        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = reply(input, emit)
        override fun importContinuation(value: ModelContinuation) = Unit
        override fun exportContinuation(): ModelContinuation? = null
        override fun close() { closes++ }
    }
    private class Observations : HarnessHooks {
        var completed = ""
        var failure = ""
        var retries = 0
        var final: ModelInput? = null
        override fun onCompleted(text: String) { completed = text }
        override fun onFailed(message: String) { failure = message }
        override fun onRetrying(attempt: Int, attempts: Int) { retries++ }
        override fun onToolLimit(message: String, finalInput: ModelInput?) { final = finalInput }
    }
    private fun calls(emit: (ChatStreamEvent) -> Unit, arguments: String = """{"topic":"one"}""", id: String = "call-1", name: String = "lookup", complete: Boolean = true) {
        emit(ChatStreamEvent.ToolCallDelta(0, id, name, arguments))
        emit(ChatStreamEvent.Finished("tool_calls"))
        if (complete) emit(ChatStreamEvent.Done)
    }

    @Test fun borrowedSessionRunsActualToolsAndPreservesReceiptsBeforeFinalAnswer() {
        var requests = 0
        var executions = 0
        val session = Session { request, emit ->
            if (requests++ == 0) calls(emit)
            else {
                assertEquals("call-1", request.messages.last().toolCallId)
                assertEquals("observed-result", request.messages.last().content)
                emit(ChatStreamEvent.Content("used observed-result")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
            }
        }
        val tools = object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                executions++; assertTrue(executionId.isNotBlank() && requestId.isNotBlank())
                return HarnessToolResult("observed-result", true)
            }
        }
        val seen = Observations()
        ModelLoop(session, tools, seen).run(input())
        assertEquals(1, executions); assertEquals(2, requests)
        assertEquals("used observed-result", seen.completed)
        assertEquals(0, session.closes)
        session.close(); assertEquals(1, session.closes)
    }

    @Test fun invalidWholeBatchNeverStartsAnyToolOrSpendsBudget() {
        val bad = listOf("""{"topic":17}""", """{"topic":"outside"}""", """{"topic":"one","nested":{}}""",
            """{"topic":"one","nested":{"count":0}}""", """{"topic":"one","extra":true}""", "{} trailing")
        for (arguments in bad) {
            var effects = 0
            val budget = ToolRoundBudget(1)
            val session = Session { _, emit -> calls(emit, arguments) }
            val seen = Observations()
            ModelLoop(session, object : HarnessTools {
                override fun declarations() = listOf(tool)
                override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("bad", true) }
            }, seen, budget).run(input())
            assertTrue(arguments, seen.failure.isNotEmpty()); assertEquals(arguments, 0, effects); assertEquals(1, budget.remaining)
        }
    }

    @Test fun truncationDuplicateAndUndeclaredCallsFailBeforeDispatch() {
        val cases: List<((ChatStreamEvent) -> Unit) -> Unit> = listOf(
            { emit -> calls(emit, complete = false) },
            { emit -> emit(ChatStreamEvent.ToolCallDelta(0,"same","lookup","{\"topic\":\"one\"}")); emit(ChatStreamEvent.ToolCallDelta(1,"same","lookup","{\"topic\":\"two\"}")); emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done) },
            { emit -> calls(emit, name = "unavailable") },
            { emit -> emit(ChatStreamEvent.Content("partial")); emit(ChatStreamEvent.Finished("length")); emit(ChatStreamEvent.Done) }
        )
        for (reply in cases) {
            var effects = 0
            val seen = Observations()
            val failure = runCatching { ModelLoop(Session { _, emit -> reply(emit) }, object : HarnessTools {
                override fun declarations() = listOf(tool)
                override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("bad", true) }
            }, seen).run(input()) }.exceptionOrNull()
            assertTrue(failure is ModelFailure || seen.failure.isNotEmpty())
            assertEquals(0, effects)
        }
    }

    @Test fun missingRequiredToolUsesTypedConstraintFailureWithoutHiddenRetry() {
        var requests = 0
        val session = Session { _, emit -> requests++; emit(ChatStreamEvent.Content("ordinary prose")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done) }
        val failure = assertThrows(ModelFailure::class.java) { ModelResponseCollector.collect(session, input(ToolRequirement.REQUIRED)) }
        assertEquals(ModelFailureKind.MISSING_REQUIRED_TOOL, failure.kind)
        assertEquals(1, requests)
    }

    @Test fun doneWithoutAKnownTerminalReasonCannotCommitAToolBatch() {
        for (reason in listOf(null, "unknown_terminal")) {
            val session = Session { _, emit ->
                emit(ChatStreamEvent.ToolCallDelta(0, "uncommitted", "lookup", "{\"topic\":\"one\"}"))
                emit(ChatStreamEvent.Finished(reason))
                emit(ChatStreamEvent.Done)
            }
            val failure = assertThrows(ModelFailure::class.java) { ModelResponseCollector.collect(session, input()) }
            assertEquals(ModelFailureKind.INCOMPLETE, failure.kind)
        }
    }

    @Test fun tooManyCallsRejectTheWholeBatchWithoutToolEffectsOrBudgetUse() {
        assertEquals(32, ModelToolLimits.MAX_CALLS)
        assertRejectedWithoutEffects { emit ->
            repeat(ModelToolLimits.MAX_CALLS + 1) { index ->
                emit(ChatStreamEvent.ToolCallDelta(index, "call-$index", "lookup", "{\"topic\":\"one\"}"))
            }
            emit(ChatStreamEvent.Finished("tool_calls"))
            emit(ChatStreamEvent.Done)
        }
    }

    @Test fun oversizedArgumentsRejectTheWholeBatchWithoutToolEffectsOrBudgetUse() {
        assertEquals(64000, ModelToolLimits.MAX_ARGUMENT_CHARS)
        val valid = "{\"topic\":\"one\"}"
        // The complete argument remains valid JSON; only its declared transport size is invalid.
        val oversized = valid + " ".repeat(ModelToolLimits.MAX_ARGUMENT_CHARS + 1 - valid.length)
        assertEquals(64001, oversized.length)
        assertRejectedWithoutEffects { emit -> calls(emit, arguments = oversized) }
    }

    private fun assertRejectedWithoutEffects(reply: ((ChatStreamEvent) -> Unit) -> Unit) {
        var collectorRequests = 0
        val failure = assertThrows(ModelFailure::class.java) {
            ModelResponseCollector.collect(Session { _, emit -> collectorRequests++; reply(emit) }, input())
        }
        assertEquals(ModelFailureKind.INVALID_OUTPUT, failure.kind)
        assertEquals(1, collectorRequests)

        var loopRequests = 0
        var effects = 0
        val seen = Observations()
        val budget = ToolRoundBudget(1)
        ModelLoop(Session { _, emit -> loopRequests++; reply(emit) }, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                effects++
                return HarnessToolResult("must not execute", true)
            }
        }, seen, budget).run(input())
        assertTrue(seen.failure.isNotEmpty())
        assertEquals("", seen.completed)
        assertNull(seen.final)
        assertEquals(1, loopRequests)
        assertEquals(0, seen.retries)
        assertEquals(0, effects)
        assertEquals(1, budget.remaining)
    }

    @Test fun cancellationAfterPermissionHookPreventsExecutionAndBudgetConsumption() {
        val signal = CancelSignal()
        val budget = ToolRoundBudget(1)
        val session = Session { _, emit -> calls(emit) }
        val tools = object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = error("Cancelled tool executed")
        }
        assertThrows(CancellationException::class.java) { ModelLoop(session, tools, object : HarnessHooks {
            override fun beforeToolExecution(): Boolean { signal.cancel(); return true }
        }, budget).run(input(signal = signal)) }
        assertEquals(1, budget.remaining)
    }

    @Test fun networkFailureBeforeVisibleTextRetriesOnlyInferenceAndFinalBudgetKeepsReceipts() {
        var requests = 0
        var effects = 0
        val seen = Observations()
        val session = Session { _, emit ->
            if (++requests == 1) { emit(ChatStreamEvent.ToolCallDelta(0,"partial","lookup","{\"topic\":")); throw NetworkException("reset") }
            calls(emit)
        }
        ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("receipt", true) }
        }, seen, ToolRoundBudget(1), pause = {}).run(input())
        assertEquals(2, requests); assertEquals(1, effects); assertEquals(1, seen.retries)
        assertEquals(ToolRequirement.NONE, seen.final!!.requirement)
        assertEquals("receipt", seen.final!!.messages.last().content)
        assertTrue(seen.final!!.tools.isEmpty())
    }

    @Test fun structuredStageUsesOneHistoryAndCorrectionBudgetAcrossReadsAndQueryLimit() {
        val submit = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"submit","parameters":{"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false}}"""))
        val read = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"read","parameters":{"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false}}"""))
        for (rejectAgain in listOf(false, true)) {
            var requests = 0
            var queryEffects = 0
            var reads = 0
            var prior = emptyList<ChatMessage>()
            val budget = ToolRoundBudget(1)
            val observed = mutableListOf<String?>()
            val session = Session { request, emit ->
                assertEquals(ToolRequirement.REQUIRED, request.requirement)
                assertEquals(prior, request.messages.take(prior.size))
                prior = request.messages
                assertEquals(observed.last(), request.diagnosticRequestId)
                when (++requests) {
                    1 -> calls(emit, id = "query")
                    2 -> {
                        assertFalse(request.tools.any { it.name == "lookup" })
                        assertEquals("query-receipt", request.messages.last().content)
                        calls(emit, """{"value":"bad"}""", "rejected", "submit")
                    }
                    3 -> {
                        assertEquals(0, budget.remaining)
                        val refused = request.messages.single { it.toolCallId == "rejected" }
                        assertEquals("business-reject-marker", refused.content)
                        assertEquals(Role.USER, request.messages.last().role)
                        calls(emit, """{"value":"page"}""", "page", "read")
                    }
                    4 -> {
                        assertEquals("actual-page-marker", request.messages.last().content)
                        assertEquals("page", request.messages.last().toolCallId)
                        calls(emit, """{"value":"final"}""", "final", "submit")
                    }
                    else -> error("Correction budget was reset after material page")
                }
            }
            val port = object : HarnessTools {
                override fun declarations() = listOf(tool, submit, read)
                override fun usesRoundBudget(name: String) = name == tool.name
                override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = when (call.name) {
                    "lookup" -> { queryEffects++; HarnessToolResult("query-receipt", true) }
                    "read" -> { reads++; HarnessToolResult("actual-page-marker", true) }
                    else -> if (call.id == "rejected" || rejectAgain)
                        HarnessToolResult("business-reject-marker", false, correction = IllegalArgumentException("business-reject-marker"))
                    else HarnessToolResult("accepted", true, completion = "validated-form")
                }
            }
            val policy = object : HarnessPolicy {
                override val correctionLimit = 1
                override val continueAfterToolBudget = true
                override val propagateFailures = true
                override fun correction(failure: Exception) = "Correct: " + failure.message
            }
            val loop = ModelLoop(session, port, object : HarnessHooks {
                override fun request(round: Int, attempt: Int, input: ModelInput) { observed += input.diagnosticRequestId }
            }, budget, policy = policy)
            if (rejectAgain) assertEquals("business-reject-marker",
                assertThrows(IllegalArgumentException::class.java) { loop.run(input(ToolRequirement.REQUIRED)) }.message)
            else assertEquals("validated-form", loop.run(input(ToolRequirement.REQUIRED)))
            assertEquals(4, requests); assertEquals(4, observed.size)
            assertEquals(1, queryEffects); assertEquals(1, reads); assertEquals(0, budget.remaining)
            assertEquals(0, session.closes)
        }
    }

    @Test fun protocolCorrectionAppendsInstructionWithoutInventingExecutionReceipts() {
        var requests = 0
        var effects = 0
        val session = Session { request, emit ->
            if (++requests == 1) {
                emit(ChatStreamEvent.ToolCallDelta(0, "duplicate", "lookup", """{"topic":"one"}"""))
                emit(ChatStreamEvent.ToolCallDelta(1, "duplicate", "lookup", """{"topic":"two"}"""))
                emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done)
            } else {
                assertEquals(2, requests)
                assertTrue(request.messages.none { it.role == Role.TOOL || it.toolCalls.isNotEmpty() })
                assertEquals(input().messages.single(), request.messages.first())
                assertEquals("correct invalid protocol", request.messages.last().content)
                calls(emit, id = "valid")
            }
        }
        val loop = ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                effects++
                return HarnessToolResult("actual", true, completion = "done")
            }
        }, policy = object : HarnessPolicy {
            override val correctionLimit = 1
            override fun correction(failure: Exception) = "correct invalid protocol"
        })
        assertEquals("done", loop.run(input(ToolRequirement.REQUIRED)))
        assertEquals(1, effects); assertEquals(2, requests)
    }

    @Test fun networkRetryAfterAReceiptRepeatsOnlyInferenceAndNeverTheTool() {
        var requests = 0
        var effects = 0
        var failedHistory: List<ChatMessage>? = null
        val session = Session { request, emit ->
            when (++requests) {
                1 -> calls(emit, id = "once")
                2 -> {
                    failedHistory = request.messages
                    throw NetworkException("after receipt")
                }
                3 -> {
                    assertEquals(failedHistory, request.messages)
                    assertEquals("actual-once", request.messages.single { it.toolCallId == "once" }.content)
                    emit(ChatStreamEvent.Content("done")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                else -> error("extra inference")
            }
        }
        val seen = Observations()
        ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                effects++
                return HarnessToolResult("actual-once", true)
            }
        }, seen, pause = {}, retry = object : HarnessRetryPolicy {
            override val maximumAttempts = 4
            override fun delay(failure: Exception, failedAttempt: Int) = if (failedAttempt < maximumAttempts) 0L else null
        }).run(input())
        assertEquals("done", seen.completed)
        assertEquals(1, effects); assertEquals(3, requests); assertEquals(1, seen.retries)
    }

}
