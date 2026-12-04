package com.mindtravel.reduction.plugin.model.chatgptdot

import com.mindtravel.reduction.plugin.model.support.CompletionsModelSession

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelToolLimits
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.logging.runtimeadapter.span





import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.http.DeepSeekHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class ModelSessionStateTest {
    @get:Rule val temporary = TemporaryFolder()
    private val binding = ModelBinding("deepseek", "deepseek-flash", "fixture-configuration")
    private val tool = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"lookup","parameters":{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"],"additionalProperties":false}}"""))
    private val input = ModelInput(listOf(ChatMessage(Role.USER, "synthetic request")), listOf(tool), requirement = ToolRequirement.REQUIRED)
    private fun frame(delta: JSONObject, finish: String? = null) = "data: " + JSONObject().put("choices", JSONArray().put(
        JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL))) + "\n\n"
    private fun call(id: String = "one", arguments: String = "{\"n\":1}", done: Boolean = true): String =
        frame(JSONObject().put("reasoning_content", "private-state").put("tool_calls", JSONArray().put(JSONObject().put("index", 0).put("id", id)
            .put("function", JSONObject().put("name", "lookup").put("arguments", arguments)))), "tool_calls") +
            if (done) "data: [DONE]\n\n" else ""
    private fun answer() = frame(JSONObject().put("content", "complete"), "stop") + "data: [DONE]\n\n"
    private fun session(selected: ModelBinding = binding, options: ModelPluginOptions = ModelPluginOptions(), replies: (JSONObject) -> String): CompletionsModelSession {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val bytes = Buffer(); chain.request().body!!.writeTo(bytes)
            val response = replies(JSONObject(bytes.readUtf8()))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        return CompletionsModelSession(selected, DeepSeekHttp(client, "https://fixture.invalid"), "fixture-key", options)
    }
    private fun continued(call: ToolCall = ToolCall("one", "lookup", "{\"n\":1}")) = input.copy(messages = input.messages +
        ChatMessage(Role.ASSISTANT, toolCalls = listOf(call)) + ChatMessage(Role.TOOL, "observed tool output", toolCallId = call.id))

    @Test fun opaqueContinuationBindsTheActualCallAndNeverBecomesVisibleOutput() {
        val visible = mutableListOf<ChatStreamEvent>()
        val first = session { body ->
            assertEquals("auto", body.getString("tool_choice"))
            assertFalse(body.has("thinking"))
            call()
        }
        first.use { it.stream(input, visible::add) }
        assertFalse(visible.toString().contains("private-state"))

        val origin = session { call() }
        val continuation = origin.use { it.stream(input) {}; requireNotNull(it.exportContinuation()) }
        assertFalse(continuation.toString().contains("private-state"))
        var requests = 0
        session { body ->
            requests++
            val message = body.getJSONArray("messages").getJSONObject(1)
            assertEquals("private-state", message.getString("reasoning_content"))
            assertEquals("one", message.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
            answer()
        }.use {
            it.importContinuation(continuation)
            it.stream(continued()) {}
        }
        assertEquals(1, requests)
    }

    @Test fun truncatedOrInvalidArgumentsCannotReplaceLastSuccessfulPrivateState() {
        val responses = ArrayDeque(listOf(call(), call("two", done = false), call("three", "{\"n\":\"wrong\"}"), call("four")))
        session { responses.removeFirst() }.use {
            it.stream(input) {}
            val before = it.exportContinuation()!!.payload
            val truncated = assertThrows(ModelFailure::class.java) { it.stream(continued()) {} }
            assertEquals(ModelFailureKind.INCOMPLETE, truncated.kind)
            assertEquals(before, it.exportContinuation()!!.payload)
            val invalid = assertThrows(ModelFailure::class.java) { it.stream(continued()) {} }
            assertEquals(ModelFailureKind.INVALID_OUTPUT, invalid.kind)
            assertEquals(before, it.exportContinuation()!!.payload)
            it.stream(continued()) {}
            assertNotEquals(before, it.exportContinuation()!!.payload)
        }
    }

    @Test fun wrongBindingChangedCallAndClosedSessionFailBeforeHttp() {
        val continuation = session { call() }.use { it.stream(input) {}; it.exportContinuation()!! }
        var requests = 0
        session(binding.copy(model = "different")) { requests++; answer() }.use {
            val failure = assertThrows(ModelFailure::class.java) { it.importContinuation(continuation) }
            assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, failure.kind)
        }
        val changed = session { requests++; answer() }
        changed.importContinuation(continuation)
        assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, assertThrows(ModelFailure::class.java) {
            changed.stream(continued(ToolCall("one", "lookup", "{\"n\":2}"))) {}
        }.kind)
        changed.close(); changed.close()
        assertEquals(ModelFailureKind.CLOSED, assertThrows(ModelFailure::class.java) { changed.stream(input) {} }.kind)
        assertEquals(0, requests)
    }

    @Test fun cancelledResponseDoesNotCommitCandidateReasoning() {
        val cancellation = CancelSignal()
        val selected = input.copy(cancellation = cancellation)
        session { call() }.use {
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                it.stream(selected) { event -> if (event is ChatStreamEvent.ToolCallDelta) cancellation.cancel() }
            }
            assertNull(it.exportContinuation())
        }
    }

    @Test fun dotReleasesRequestedLeaseAfterInvalidOutputExactlyOnce() {
        val requests = mutableListOf<JSONObject>()
        val dot = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "dot-config"), { bytes, _, _ ->
            val body = JSONObject(bytes.toString(Charsets.UTF_8)); requests += body
            if (body.has("dots_release_tool_lease")) ("" withStatus 200)
            else {
                val response = JSONObject().put("metadata", body.getJSONObject("metadata"))
                    .put("output", JSONArray().put(JSONObject().put("type", "function_call").put("call_id", "dot-call")
                        .put("name", "lookup").put("arguments", "{\"n\":\"invalid\"}")))
                "data: " + JSONObject().put("type", "response.completed").put("response", response) + "\n\n" withStatus 200
            }
        })
        val failure = assertThrows(ModelFailure::class.java) { dot.stream(input) {} }
        assertEquals(ModelFailureKind.INVALID_OUTPUT, failure.kind)
        assertEquals(2, requests.size)
        dot.close(); dot.close()
        assertEquals(2, requests.size)
        assertEquals(requests[0].getJSONObject("metadata").getString("dots_tool_lease"), requests[1].getString("dots_release_tool_lease"))
    }

    @Test fun dotCleanupFailureIsObservableAndSuppressedUnderPrimaryFailure() {
        var releases = 0
        val dot = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "dot-config"), { bytes, _, _ ->
            val body = JSONObject(bytes.toString(Charsets.UTF_8))
            if (body.has("dots_release_tool_lease")) { releases++; ("" withStatus 503) }
            else ("data: {\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n" withStatus 200)
        })
        val failure = assertThrows(ModelFailure::class.java) { dot.use { it.stream(input) {} } }
        assertEquals(ModelFailureKind.INCOMPLETE, failure.kind)
        assertEquals(1, failure.suppressed.size)
        assertEquals(1, releases)
        assertEquals(ModelFailureKind.CLEANUP_FAILED, assertThrows(ModelFailure::class.java) { dot.close() }.kind)
        assertEquals(2, releases)
    }

    @Test fun opaqueContinuationIsOmittedFromPairedWireDiagnostics() {
        val value = session { call() }.use { it.stream(input) {}; it.exportContinuation()!! }
        val packet = JSONObject().put("message", JSONObject().put("content", "visible answer")
            .put("continuation", JSONObject().put("provider", value.binding.provider)
                .put("model", value.binding.model).put("payload", value.payload)))
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(temporary.newFolder()).use { log ->
            val safe = com.mindtravel.reduction.runtime.http.DiagnosticModelData.visible(log.span("fixture", "model"), packet) as JSONObject
            assertEquals("visible answer", safe.getJSONObject("message").getString("content"))
            assertFalse(safe.toString().contains("private-state"))
            assertEquals("hidden_reasoning", safe.getJSONObject("message").getJSONObject("continuation").getString("diagnosticOmission"))
        }
    }

    @Test fun conflictingImportedSnapshotsCannotOverwriteEarlierCallIdentity() {
        val original = session { call() }.use { it.stream(input) {}; it.exportContinuation()!! }
        val changed = JSONObject(original.payload).apply {
            getJSONArray("calls").getJSONObject(0).getJSONObject("call").getJSONObject("function").put("arguments", "{\"n\":2}")
        }
        var http = 0
        session { http++; answer() }.use {
            it.importContinuation(original)
            val before = it.exportContinuation()!!.payload
            assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, assertThrows(ModelFailure::class.java) {
                it.importContinuation(ModelContinuation(binding, changed.toString()))
            }.kind)
            assertEquals(before, it.exportContinuation()!!.payload)
            assertEquals(0, http)
            it.stream(continued()) {}
            assertEquals(1, http)
        }
    }

    @Test fun disabledThinkingAndOtherProvidersNeverReplayReasoningAcrossToolRounds() {
        for (provider in listOf("deepseek", "dsh", "chatgpt")) {
            val selected = binding.copy(provider = provider)
            val options = if (provider == "chatgpt") ModelPluginOptions() else ModelPluginOptions(provider,
                JSONObject().put("thinking", JSONObject().put("type", "disabled")))
            var requests = 0
            session(selected, options) { body ->
                assertEquals("required", body.getString("tool_choice"))
                if (provider != "chatgpt") assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
                if (++requests == 1) call() else {
                    assertFalse(body.getJSONArray("messages").getJSONObject(1).has("reasoning_content"))
                    answer()
                }
            }.use {
                it.stream(input) {}
                val before = it.exportContinuation()!!.payload
                it.stream(continued()) {}
                assertEquals(before, it.exportContinuation()!!.payload)
                assertEquals(2, requests)
                assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, assertThrows(ModelFailure::class.java) {
                    it.stream(continued(ToolCall("one", "lookup", "{\"n\":2}"))) {}
                }.kind)
                assertEquals(2, requests)
            }
        }
    }

    @Test fun completionAdapterRejectsOverflowAndDoesNotConsumePostTerminalData() {
        val calls = JSONArray(List(ModelToolLimits.MAX_CALLS + 1) { index -> JSONObject().put("index", index)
            .put("id", "overflow-" + index).put("function", JSONObject().put("name", "lookup").put("arguments", "{\"n\":1}")) })
        val tooMany = frame(JSONObject().put("reasoning_content", "uncommitted-many").put("tool_calls", calls), "tool_calls") + "data: [DONE]\n\n"
        val tooLong = call("long", " ".repeat(ModelToolLimits.MAX_ARGUMENT_CHARS) + "{\"n\":1}")
        val afterDone = call("terminal") + call("ignored-late-call")
        val replies = ArrayDeque(listOf(call(), tooMany, tooLong, afterDone))
        session { replies.removeFirst() }.use { model ->
            model.stream(input) {}
            val before = model.exportContinuation()!!.payload
            repeat(2) {
                var completed = 0
                assertEquals(ModelFailureKind.INVALID_OUTPUT, assertThrows(ModelFailure::class.java) {
                    model.stream(continued()) { event -> if (event == ChatStreamEvent.Done) completed++ }
                }.kind)
                assertEquals(0, completed)
                assertEquals(before, model.exportContinuation()!!.payload)
            }
            val events = mutableListOf<ChatStreamEvent>()
            model.stream(continued(), events::add)
            assertEquals(1, events.count { it == ChatStreamEvent.Done })
            assertEquals(listOf("terminal"), events.filterIsInstance<ChatStreamEvent.ToolCallDelta>().mapNotNull { it.id })
            val accepted = model.exportContinuation()!!.payload
            assertTrue(accepted.contains("terminal"))
            assertFalse(accepted.contains("ignored-late-call"))
        }
    }

    @Test fun responsesAdapterRejectsOverflowBeforePublishingCallsAndStillReleasesItsLease() {
        val overflow = List(ModelToolLimits.MAX_CALLS + 1) { index -> ToolCall("many-" + index, "lookup", "{\"n\":1}") }
        val long = listOf(ToolCall("long", "lookup", " ".repeat(ModelToolLimits.MAX_ARGUMENT_CHARS) + "{\"n\":1}"))
        for (calls in listOf(overflow, long)) {
            val requests = mutableListOf<JSONObject>()
            val events = mutableListOf<ChatStreamEvent>()
            val model = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "overflow-config"), { bytes, _, _ ->
                val packet = JSONObject(bytes.toString(Charsets.UTF_8)); requests += packet
                if (packet.has("dots_release_tool_lease")) ("" withStatus 200) else {
                    val output = JSONArray(calls.map { call -> JSONObject().put("type", "function_call")
                        .put("call_id", call.id).put("name", call.name).put("arguments", call.arguments) })
                    "data: " + JSONObject().put("type", "response.completed").put("response", JSONObject()
                        .put("metadata", packet.getJSONObject("metadata")).put("output", output)) + "\n\n" withStatus 200
                }
            })
            assertEquals(ModelFailureKind.INVALID_OUTPUT, assertThrows(ModelFailure::class.java) { model.stream(input, events::add) }.kind)
            assertTrue(events.isEmpty())
            model.close(); model.close()
            assertEquals(2, requests.size)
            assertEquals(requests.first().getJSONObject("metadata").getString("dots_tool_lease"), requests.last().getString("dots_release_tool_lease"))
        }
    }

    @Test fun completionAdapterAcceptsTheSharedCallAndArgumentBoundaries() {
        for (many in listOf(false, true)) {
            val count = if (many) ModelToolLimits.MAX_CALLS else 1
            val arguments = if (many) "{\"n\":1}" else " ".repeat(ModelToolLimits.MAX_ARGUMENT_CHARS - 7) + "{\"n\":1}"
            val calls = JSONArray(List(count) { index -> JSONObject().put("index", index).put("id", "bound-" + index)
                .put("function", JSONObject().put("name", "lookup").put("arguments", arguments)) })
            session { frame(JSONObject().put("tool_calls", calls), "tool_calls") + "data: [DONE]\n\n" }.use { model ->
                var completed = 0
                model.stream(input) { if (it == ChatStreamEvent.Done) completed++ }
                assertEquals(1, completed)
                assertEquals(count, JSONObject(model.exportContinuation()!!.payload).getJSONArray("calls").length())
            }
        }
    }

    @Test fun failedToolFreeLeaseReleasePreventsSamplingAndOnlyExplicitCloseRetriesRelease() {
        var models = 0
        var releases = 0
        val dot = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "dot-config"), { bytes, _, _ ->
            val body = JSONObject(bytes.toString(Charsets.UTF_8))
            if (body.has("dots_release_tool_lease")) { releases++; ("" withStatus 503) }
            else {
                models++
                val response = JSONObject().put("metadata", body.getJSONObject("metadata"))
                    .put("output", JSONArray().put(JSONObject().put("type", "function_call").put("call_id", "dot-call")
                        .put("name", "lookup").put("arguments", "{\"n\":1}")))
                "data: " + JSONObject().put("type", "response.completed").put("response", response) + "\n\n" withStatus 200
            }
        })
        dot.stream(input) {}
        val finalInput = input.copy(tools = emptyList(), requirement = ToolRequirement.NONE)
        repeat(2) {
            assertEquals(ModelFailureKind.CLEANUP_FAILED, assertThrows(ModelFailure::class.java) { dot.stream(finalInput) {} }.kind)
        }
        assertEquals(1, models)
        assertEquals(1, releases)
        repeat(2) { assertEquals(ModelFailureKind.CLEANUP_FAILED, assertThrows(ModelFailure::class.java) { dot.close() }.kind) }
        assertEquals(3, releases)
        assertEquals(ModelFailureKind.CLOSED, assertThrows(ModelFailure::class.java) { dot.negotiate(input) }.kind)
    }
}


private infix fun String.withStatus(code: Int) = com.mindtravel.reduction.runtime.api.model.ModelTransportResponse(code, body = this)
