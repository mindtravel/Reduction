package com.mindtravel.reduction.runtime.lifecycle.loop

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelToolLimits
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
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
        val events = mutableListOf<Pair<String, JSONObject>>()
        override fun onCompleted(text: String) { completed = text }
        override fun onFailed(message: String) { failure = message }
        override fun onRetrying(attempt: Int, attempts: Int) { retries++ }
        override fun event(type: String, round: Int, data: JSONObject) { events += type to JSONObject(data.toString()) }
    }
    private fun calls(emit: (ChatStreamEvent) -> Unit, arguments: String = """{"topic":"one"}""", id: String = "call-1", name: String = "lookup", complete: Boolean = true) {
        emit(ChatStreamEvent.ToolCallDelta(0, id, name, arguments))
        emit(ChatStreamEvent.Finished("tool_calls"))
        if (complete) emit(ChatStreamEvent.Done)
    }

    private val noTools = object : HarnessTools {
        override fun declarations() = emptyList<ToolSpec>()
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult =
            error("A text reply must not execute tools")
    }

    @Test fun markdownWhitespaceSurvivesEveryStreamingBoundary() {
        val source = "    first = 1\n\n## 测试目录\n\n" +
            "| 目录 | 数量 |\n| --- | ---: |\n| 知识库 | 37 |\n| 测试 | 25 |\n\n" +
            "**1. 保留格式。** 后续说明。\n\n```python\nif ready:\n    run()\n```\n\n末尾  \n换行。\n"
        val fragments = listOf(listOf(source), source.map(Char::toString))
        for (chunks in fragments) {
            val streamed = StringBuilder()
            var completed: String? = null
            val session = Session { _, emit ->
                chunks.forEach { emit(ChatStreamEvent.Content(it)) }
                emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
            }
            val result = ModelLoop(session, noTools, object : HarnessHooks {
                override fun onToken(text: String) { streamed.append(text) }
                override fun onCompleted(text: String) { completed = text }
                override fun onFailed(message: String) = fail(message)
            }).run(input(ToolRequirement.NONE))
            assertEquals("H08 streamed Markdown with ${chunks.size} chunks", source, streamed.toString())
            assertEquals("H08 completed Markdown", source, completed)
            assertEquals("H08 returned Markdown", source, result)
        }
    }

    @Test fun whitespaceBeforeNetworkRetryBelongsOnlyToTheSuccessfulAttempt() {
        var requests = 0
        var retries = 0
        val streamed = StringBuilder()
        val session = Session { _, emit ->
            if (++requests == 1) {
                emit(ChatStreamEvent.Content("\n\t"))
                throw NetworkException("reset before visible text")
            }
            listOf("    ", "code", "\n").forEach { emit(ChatStreamEvent.Content(it)) }
            emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
        }
        val result = ModelLoop(session, noTools, object : HarnessHooks {
            override fun onToken(text: String) { streamed.append(text) }
            override fun onRetrying(attempt: Int, attempts: Int) {
                assertEquals("Whitespace must not publish a failed attempt", "", streamed.toString())
                retries++
            }
        }, pause = {}).run(input(ToolRequirement.NONE))
        assertEquals(2, requests); assertEquals(1, retries)
        assertEquals("    code\n", result)
        assertEquals(result, streamed.toString())
    }

    @Test fun whitespaceOnlyReplyStillFailsWithoutPublishingAnEmptyAnswer() {
        val seen = Observations()
        val session = Session { _, emit ->
            listOf(" ", "\n", "\t", "").forEach { emit(ChatStreamEvent.Content(it)) }
            emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
        }
        assertNull(ModelLoop(session, noTools, seen).run(input(ToolRequirement.NONE)))
        assertEquals("", seen.completed)
        assertEquals("模型没有返回内容", seen.failure)
    }

    @Test fun toolPicturesReachTheNextModelRequestAlongsideTheReceipt() {
        val image = com.mindtravel.reduction.runtime.api.model.ChatImage("poster","image/png","iVBORw0KGgo=")
        val tools = object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String) =
                HarnessToolResult("poster text", true, pictures=listOf(image))
        }
        var requests = 0
        val session = Session { request, emit ->
            if (requests++ == 0) calls(emit) else {
                val (receipt, pictures) = request.messages.takeLast(2)
                assertEquals("call-1", receipt.toolCallId)
                assertEquals("poster text", receipt.content)
                val part = pictures.toJson().getJSONArray("content").getJSONObject(1)
                assertEquals("data:image/png;base64,iVBORw0KGgo=", part.getJSONObject("image_url").getString("url"))
                emit(ChatStreamEvent.Content("seen"))
                emit(ChatStreamEvent.Finished("stop"))
                emit(ChatStreamEvent.Done)
            }
        }
        assertEquals("seen", ModelLoop(session, tools, Observations()).run(input()))
        assertEquals(2,requests)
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

    @Test fun invalidArgumentsReturnThatToolsFailureAndTheTurnContinues() {
        var requests = 0
        val executed = mutableListOf<String>()
        val session = Session { request, emit ->
            when (++requests) {
                1 -> calls(emit, """{"topic":17}""", id = "bad")
                2 -> {
                    assertEquals("工具 lookup 的参数不符合声明", request.messages.single { it.toolCallId == "bad" }.content)
                    calls(emit, """{"topic":"one"}""", id = "good")
                }
                3 -> {
                    assertEquals("receipt-good", request.messages.single { it.toolCallId == "good" }.content)
                    emit(ChatStreamEvent.Content("done")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                else -> error("Unexpected inference")
            }
        }
        val seen = Observations()
        val answer = ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                executed += call.id
                return HarnessToolResult("receipt-" + call.id, true)
            }
        }, seen).run(input())
        assertEquals(listOf("good"), executed)
        assertEquals("done", answer)
        assertEquals(3, requests)
    }

    @Test fun aValidCallInTheSameBatchStillRunsBesideAnInvalidCall() {
        var requests = 0
        val executed = mutableListOf<String>()
        val session = Session { request, emit ->
            when (++requests) {
                1 -> {
                    emit(ChatStreamEvent.ToolCallDelta(0, "bad", "lookup", """{"topic":17}"""))
                    emit(ChatStreamEvent.ToolCallDelta(1, "good", "lookup", """{"topic":"two"}"""))
                    emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done)
                }
                2 -> {
                    assertEquals("工具 lookup 的参数不符合声明", request.messages.single { it.toolCallId == "bad" }.content)
                    assertEquals("receipt-good", request.messages.single { it.toolCallId == "good" }.content)
                    emit(ChatStreamEvent.Content("done")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                else -> error("Unexpected inference")
            }
        }
        val answer = ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                executed += call.id
                return HarnessToolResult("receipt-" + call.id, true)
            }
        }).run(input())
        assertEquals(listOf("good"), executed)
        assertEquals("done", answer)
    }

    @Test fun argumentsThatAreNotOneJsonObjectAreThatToolsFailure() {
        var requests = 0
        val session = Session { request, emit ->
            when (++requests) {
                1 -> calls(emit, "{broken", id = "bad")
                2 -> {
                    assertEquals("工具参数必须是完整 JSON 对象", request.messages.single { it.toolCallId == "bad" }.content)
                    calls(emit, """{"topic":"one"}""", id = "good")
                }
                3 -> {
                    emit(ChatStreamEvent.Content("done")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                else -> error("Unexpected inference")
            }
        }
        val executed = mutableListOf<String>()
        val answer = ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                executed += call.id
                return HarnessToolResult("receipt-" + call.id, true)
            }
        }).run(input())
        assertEquals(listOf("good"), executed)
        assertEquals("done", answer)
    }

    @Test fun repeatingInvalidArgumentsStopAtThePerTurnBound() {
        var requests = 0
        var effects = 0
        val session = Session { _, emit -> requests++; calls(emit, """{"topic":17}""", id = "bad-$requests") }
        val seen = Observations()
        ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("bad", true) }
        }, seen).run(input())
        assertEquals(ModelLoop.INVALID_CALL_RETRIES + 1, requests)
        assertEquals("工具 lookup 的参数不符合声明", seen.failure)
        assertEquals(0, effects)
    }

    @Test fun invalidArgumentsNeverStartAnyToolAndAreBounded() {
        val bad = listOf("""{"topic":17}""", """{"topic":"outside"}""", """{"topic":"one","nested":{}}""",
            """{"topic":"one","nested":{"count":0}}""", """{"topic":"one","extra":true}""", "{} trailing")
        for (arguments in bad) {
            var requests = 0
            var effects = 0
            val session = Session { _, emit -> requests++; calls(emit, arguments, id = "bad-$requests") }
            val seen = Observations()
            ModelLoop(session, object : HarnessTools {
                override fun declarations() = listOf(tool)
                override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("bad", true) }
            }, seen).run(input())
            assertEquals(arguments, ModelLoop.INVALID_CALL_RETRIES + 1, requests)
            assertTrue(arguments, seen.failure.isNotEmpty()); assertEquals(arguments, 0, effects)
        }
    }

    @Test fun truncationDuplicateAndUndeclaredCallsFailBeforeDispatch() {
        val cases = listOf(
            Triple<((ChatStreamEvent) -> Unit) -> Unit, ModelFailureKind?, String?>(
                { emit -> calls(emit, complete = false) }, ModelFailureKind.INCOMPLETE, null),
            Triple(
                { emit -> emit(ChatStreamEvent.ToolCallDelta(0,"same","lookup","{\"topic\":\"one\"}")); emit(ChatStreamEvent.ToolCallDelta(1,"same","lookup","{\"topic\":\"two\"}")); emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done) },
                null, "模型返回重复的工具调用 ID"),
            Triple(
                { emit -> calls(emit, name = "unavailable") },
                null, "模型调用了未声明的工具：unavailable"),
            Triple(
                { emit -> emit(ChatStreamEvent.Content("partial")); emit(ChatStreamEvent.Finished("length")); emit(ChatStreamEvent.Done) },
                ModelFailureKind.INCOMPLETE, null)
        )
        for ((reply, expectedKind, expectedFailure) in cases) {
            var effects = 0
            val seen = Observations()
            val failure = runCatching { ModelLoop(Session { _, emit -> reply(emit) }, object : HarnessTools {
                override fun declarations() = listOf(tool)
                override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("bad", true) }
            }, seen).run(input()) }.exceptionOrNull()
            if (expectedKind != null) {
                assertTrue("Expected a typed model failure, got $failure", failure is ModelFailure)
                assertEquals(expectedKind, (failure as ModelFailure).kind)
            } else {
                assertNull("Expected the loop to report a failure instead of throwing, got $failure", failure)
                assertEquals(expectedFailure, seen.failure)
            }
            assertEquals(0, effects)
        }
    }

    @Test fun anUndeclaredToolCorrectionReturnsTheModelToTheDeclaredTools() {
        var requests = 0
        val executed = mutableListOf<String>()
        val corrections = mutableListOf<String>()
        val session = Session { request, emit ->
            when (++requests) {
                1 -> calls(emit, name = "not_declared")
                2 -> {
                    val correction = request.messages.last()
                    assertEquals(Role.USER, correction.role)
                    corrections += correction.content.orEmpty()
                    calls(emit, id = "good")
                }
                3 -> {
                    assertEquals("receipt-good", request.messages.single { it.toolCallId == "good" }.content)
                    emit(ChatStreamEvent.Content("done")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                else -> error("Unexpected inference")
            }
        }
        val seen = Observations()
        val answer = ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                executed += call.id
                return HarnessToolResult("receipt-" + call.id, true)
            }
        }, seen, policy = object : HarnessPolicy {
            override val correctionLimit = 2
            override fun correction(failure: Exception) = "只能调用已声明的工具：lookup。原因：" + failure.message
        }).run(input())
        assertEquals("done", answer)
        assertEquals(listOf("good"), executed)
        assertEquals(3, requests)
        assertEquals(1, corrections.size)
        assertTrue(corrections.single().contains("lookup"))
        val invalid = seen.events.single { it.first == "invalid_model_output" }
        assertEquals("INVALID_OUTPUT", invalid.second.getString("kind"))
        assertTrue(invalid.second.getString("message").contains("未声明的工具"))
    }

    @Test fun anUndeclaredToolEndsWithAReadableReasonWhenTheCorrectionBudgetIsExhausted() {
        var requests = 0
        var effects = 0
        val session = Session { _, emit -> requests++; calls(emit, name = "not_declared", id = "bad-$requests") }
        val seen = Observations()
        val answer = ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                effects++
                return HarnessToolResult("bad", true)
            }
        }, seen, policy = object : HarnessPolicy {
            override val correctionLimit = 1
            override fun correction(failure: Exception) = "只能调用已声明的工具：lookup"
        }).run(input())
        assertNull(answer)
        assertEquals(2, requests)
        assertEquals(0, effects)
        assertEquals(2, seen.events.count { it.first == "invalid_model_output" })
        assertTrue(seen.failure, seen.failure.contains("未声明的工具"))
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

    @Test fun tooManyCallsRejectTheWholeBatchWithoutToolEffects() {
        assertEquals(32, ModelToolLimits.MAX_CALLS)
        assertRejectedWithoutEffects { emit ->
            repeat(ModelToolLimits.MAX_CALLS + 1) { index ->
                emit(ChatStreamEvent.ToolCallDelta(index, "call-$index", "lookup", "{\"topic\":\"one\"}"))
            }
            emit(ChatStreamEvent.Finished("tool_calls"))
            emit(ChatStreamEvent.Done)
        }
    }

    @Test fun oversizedArgumentsRejectTheWholeBatchWithoutToolEffects() {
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
        ModelLoop(Session { _, emit -> loopRequests++; reply(emit) }, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                effects++
                return HarnessToolResult("must not execute", true)
            }
        }, seen).run(input())
        assertTrue(seen.failure.isNotEmpty())
        assertEquals("", seen.completed)
        assertEquals(1, loopRequests)
        assertEquals(0, seen.retries)
        assertEquals(0, effects)
    }

    @Test fun cancellationAfterPermissionHookPreventsExecution() {
        val signal = CancelSignal()
        val session = Session { _, emit -> calls(emit) }
        val tools = object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = error("Cancelled tool executed")
        }
        assertThrows(CancellationException::class.java) { ModelLoop(session, tools, object : HarnessHooks {
            override fun beforeToolExecution(): Boolean { signal.cancel(); return true }
        }).run(input(signal = signal)) }
    }

    @Test fun networkFailureBeforeVisibleTextRetriesOnlyInferenceAndKeepsReceipts() {
        var requests = 0
        var effects = 0
        val seen = Observations()
        val session = Session { request, emit ->
            when (++requests) {
                1 -> { emit(ChatStreamEvent.ToolCallDelta(0, "partial", "lookup", """{"topic":""")); throw NetworkException("reset") }
                2 -> calls(emit)
                3 -> {
                    assertEquals("receipt", request.messages.last().content)
                    assertEquals("call-1", request.messages.last().toolCallId)
                    emit(ChatStreamEvent.Content("finished"))
                    emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                else -> error("Unexpected inference")
            }
        }
        ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult { effects++; return HarnessToolResult("receipt", true) }
        }, seen, pause = {}).run(input())
        assertEquals(3, requests); assertEquals(1, effects); assertEquals(1, seen.retries)
        assertEquals("finished", seen.completed)
    }

    @Test fun structuredStageUsesOneHistoryAndCorrectionPolicyAcrossReads() {
        val submit = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"submit","parameters":{"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false}}"""))
        val read = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"read","parameters":{"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false}}"""))
        for (rejectAgain in listOf(false, true)) {
            var requests = 0
            var queryEffects = 0
            var reads = 0
            var prior = emptyList<ChatMessage>()
            val observed = mutableListOf<String?>()
            val session = Session { request, emit ->
                assertEquals(ToolRequirement.REQUIRED, request.requirement)
                assertEquals(prior, request.messages.take(prior.size))
                prior = request.messages
                assertEquals(observed.last(), request.diagnosticRequestId)
                when (++requests) {
                    1 -> calls(emit, id = "query")
                    2 -> {
                        assertTrue(request.tools.any { it.name == "lookup" })
                        assertEquals("query-receipt", request.messages.last().content)
                        calls(emit, """{"value":"bad"}""", "rejected", "submit")
                    }
                    3 -> {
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
                override val propagateFailures = true
                override fun correction(failure: Exception) = "Correct: " + failure.message
            }
            val loop = ModelLoop(session, port, object : HarnessHooks {
                override fun request(round: Int, attempt: Int, input: ModelInput) { observed += input.diagnosticRequestId }
            }, policy = policy)
            if (rejectAgain) assertEquals("business-reject-marker",
                assertThrows(IllegalArgumentException::class.java) { loop.run(input(ToolRequirement.REQUIRED)) }.message)
            else assertEquals("validated-form", loop.run(input(ToolRequirement.REQUIRED)))
            assertEquals(4, requests); assertEquals(4, observed.size)
            assertEquals(1, queryEffects); assertEquals(1, reads)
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

    @Test fun productiveBatchesRemainDeclaredBeyondTheFormerLimitAndKeepEveryReceipt() {
        val effects = mutableListOf<String>()
        var requests = 0
        val seen = Observations()
        val session = Session { request, emit ->
            requests++
            assertEquals(listOf(tool), request.tools)
            assertEquals(effects.map { "receipt:" + it }, request.messages.filter { it.role == Role.TOOL }.map { it.content })
            if (effects.size < 40) calls(emit, id = "call-" + requests)
            else {
                emit(ChatStreamEvent.Content("Orchestrator accepted forty receipts"))
                emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
            }
        }
        ModelLoop(session, object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                assertFalse(call.id in effects); effects += call.id
                return HarnessToolResult("receipt:" + call.id, true)
            }
        }, seen).run(input())
        assertEquals(40, effects.size)
        assertEquals(41, requests)
        assertEquals("Orchestrator accepted forty receipts", seen.completed)
    }

    @Test fun userCancellationAfterFortyBatchesPreventsTheNextEffect() {
        val signal = CancelSignal()
        var effects = 0
        var requests = 0
        val session = Session { _, emit -> calls(emit, id = "call-" + ++requests) }
        val tools = object : HarnessTools {
            override fun declarations() = listOf(tool)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                effects++
                return HarnessToolResult("receipt-" + effects, true)
            }
        }
        assertThrows(CancellationException::class.java) {
            ModelLoop(session, tools, object : HarnessHooks {
                override fun afterToolBatch(): ToolBatchControl {
                    if (effects == 40) signal.cancel()
                    return ToolBatchControl()
                }
            }).run(input(signal = signal))
        }
        assertEquals(40, effects)
        assertEquals(40, requests)
    }

}
