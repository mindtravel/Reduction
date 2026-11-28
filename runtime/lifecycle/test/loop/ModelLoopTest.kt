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
}
