package com.mindtravel.reduction.plugin.model.adapters.chat




import com.mindtravel.reduction.plugin.model.support.CodexModelSession
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.sun.net.httpserver.HttpServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** MS04/MS05: an outer session can recover only after its rejected remote RPC has been retired. */
class GptDotCandidateRecoveryTest {
    private val tool = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"lookup","parameters":{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"],"additionalProperties":false}}"""))
    private val input = ModelInput(listOf(ChatMessage(Role.USER, "SYNTHETIC_INITIAL")), listOf(tool), requirement = ToolRequirement.REQUIRED)

    private enum class Fault { NONE, SCHEMA, ARGUMENT_JSON, CALL_FIELD, DUPLICATE_ID, UNKNOWN_TOOL, MISSING_RESPONSE, MISSING_OUTPUT, FOREIGN_LEASE }

    @Test fun rejectedCompletedCandidatesReleaseBeforeExplicitCorrectionAndNeverReachTools() {
        for (fault in Fault.entries.filter { it != Fault.NONE }) {
            PendingRpcFixture(fault).use { fixture ->
                fixture.session().use { model ->
                    val events = mutableListOf<ChatStreamEvent>()
                    val failure = assertThrows(ModelFailure::class.java) { model.stream(input, events::add) }
                    assertEquals(fault.toString(), ModelFailureKind.INVALID_OUTPUT, failure.kind)
                    assertTrue(events.isEmpty())
                    assertEquals(1, fixture.modelRequests.size)
                    val rejectedLease = fixture.modelRequests.single().getJSONObject("metadata").getString("dots_tool_lease")
                    assertEquals(listOf(rejectedLease), fixture.releases)
                    assertEquals(0, fixture.pendingCount)
                    assertEquals(0, fixture.receipts.size)
                    assertEquals(0, fixture.replayedCandidates)
                    assertEquals(listOf("model", "release"), fixture.order)

                    val correction = input.copy(messages = input.messages + ChatMessage(Role.USER, "SYNTHETIC_CORRECTION"))
                    val accepted = collect(model, correction).single()
                    assertEquals("call-2", accepted.id)
                    val correctedLease = fixture.modelRequests.last().getJSONObject("metadata").getString("dots_tool_lease")
                    assertNotEquals(rejectedLease, correctedLease)
                    assertEquals(2, fixture.acquisitions)
                    var effects = 0
                    assertEquals(1, JSONObject(accepted.arguments).getInt("n"))
                    effects++
                    val result = mutableListOf<ChatStreamEvent>()
                    model.stream(withReceipt(correction, accepted), result::add)
                    assertEquals(1, effects)
                    assertEquals(listOf(accepted.id), fixture.receipts)
                    assertEquals("SYNTHETIC_RECEIPT\nSYNTHETIC_LATE_CONTEXT", result.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text })
                    assertEquals(0, fixture.pendingCount)
                    assertEquals(0, fixture.replayedCandidates)
                    assertEquals(listOf("model", "release", "model", "model"), fixture.order)
                    assertTrue(fixture.errors.toString(), fixture.errors.isEmpty())
                }
                assertEquals(1, fixture.releases.size)
            }
        }
    }

    @Test fun failedCandidateReleasePreservesPrimaryFailureAndFencesAllLaterSampling() {
        PendingRpcFixture(Fault.SCHEMA, releaseSucceeds = false).use { fixture ->
            val model = fixture.session()
            try {
                val failure = assertThrows(ModelFailure::class.java) { model.stream(input) {} }
                assertEquals(ModelFailureKind.INVALID_OUTPUT, failure.kind)
                assertEquals(1, failure.suppressed.size)
                assertEquals(ModelFailureKind.CLEANUP_FAILED, (failure.suppressed.single() as ModelFailure).kind)
                assertEquals(1, fixture.pendingCount)
                val requests = fixture.wire.size
                repeat(2) {
                    val blocked = assertThrows(ModelFailure::class.java) {
                        model.stream(input.copy(messages = input.messages + ChatMessage(Role.USER, "SYNTHETIC_CORRECTION"))) {}
                    }
                    assertEquals(ModelFailureKind.CLEANUP_FAILED, blocked.kind)
                    assertEquals(requests, fixture.wire.size)
                }
                assertEquals(ModelFailureKind.CLEANUP_FAILED, assertThrows(ModelFailure::class.java) { model.negotiate(input) }.kind)
                assertEquals(1, fixture.modelRequests.size)
                assertEquals(1, fixture.releases.size)
                assertTrue(fixture.receipts.isEmpty())
            } finally {
                repeat(2) { assertEquals(ModelFailureKind.CLEANUP_FAILED, assertThrows(ModelFailure::class.java) { model.close() }.kind) }
            }
            assertEquals(3, fixture.releases.size)
            assertEquals(4, fixture.wire.size)
            assertEquals(1, fixture.releases.toSet().size)
            assertEquals(1, fixture.pendingCount)
            assertTrue(fixture.errors.toString(), fixture.errors.isEmpty())
        }
    }

    @Test fun transientContinuationRetriesTheSameLeaseAndReceiptWithoutRepeatingEffects() {
        PendingRpcFixture(Fault.NONE, transientContinuation = true).use { fixture ->
            fixture.session().use { model ->
                val call = collect(model, input).single()
                var effects = 0
                assertEquals(1, JSONObject(call.arguments).getInt("n"))
                effects++
                val continuation = withReceipt(input, call)
                assertThrows(NetworkException::class.java) { model.stream(continuation) {} }
                assertEquals(2, fixture.modelRequests.size)
                assertEquals(1, fixture.pendingCount)
                assertTrue(fixture.releases.isEmpty())
                assertTrue(fixture.receipts.isEmpty())
                val events = mutableListOf<ChatStreamEvent>()
                model.stream(continuation, events::add)
                assertEquals(1, effects)
                assertEquals(3, fixture.modelRequests.size)
                assertEquals(1, fixture.modelRequests.map { it.getJSONObject("metadata").getString("dots_tool_lease") }.distinct().size)
                assertEquals(fixture.modelRequests[1].toString(), fixture.modelRequests[2].toString())
                assertEquals(listOf(call.id), fixture.receipts)
                assertEquals("SYNTHETIC_RECEIPT\nSYNTHETIC_LATE_CONTEXT", events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text })
                assertEquals(1, fixture.acquisitions)
                assertEquals(0, fixture.replayedCandidates)
                assertTrue(fixture.releases.isEmpty())
                assertTrue(fixture.errors.toString(), fixture.errors.isEmpty())
            }
            assertTrue(fixture.releases.isEmpty())
        }
    }

    @Test fun pendingRpcFixtureRejectsUserOnlyContinuationAndReplaysOnlyIdenticalRequests() {
        PendingRpcFixture(Fault.NONE).use { fixture ->
            val lease = "a".repeat(32)
            val packet = JSONObject().put("model", "fixture").put("tools", JSONArray().put(tool.toResponsesJson()))
                .put("metadata", JSONObject().put("dots_tool_lease", lease)).put("input", JSONArray().put(
                    JSONObject().put("type", "message").put("role", "user").put("content", JSONArray().put(
                        JSONObject().put("type", "input_text").put("text", "SYNTHETIC_INITIAL")))))
            val first = fixture.post(packet.toString().toByteArray(), CancelSignal())
            val replay = fixture.post(packet.toString().toByteArray(), CancelSignal())
            assertEquals(first.statusCode, replay.statusCode)
            assertEquals(first.body, replay.body)
            assertEquals(1, fixture.replayedCandidates)
            val changed = JSONObject(packet.toString()).apply {
                getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0).put("text", "SYNTHETIC_NEW_PAGE")
            }
            val rejected = fixture.post(changed.toString().toByteArray(), CancelSignal())
            assertTrue(rejected.body.contains("pending_tool_output_missing"))
            assertEquals(409, rejected.statusCode)
            assertEquals(1, fixture.pendingCount)
            assertTrue(fixture.receipts.isEmpty())
            fixture.post(JSONObject().put("dots_release_tool_lease", lease).toString().toByteArray(), CancelSignal())
            assertEquals(0, fixture.pendingCount)
            assertTrue(fixture.errors.isEmpty())
        }
    }

    @Test fun codexOrdinaryMessagesKeepTheirTypesAlongsideCallsAndReceipts() {
        var packet: JSONObject? = null
        val call = ToolCall("history-call", "lookup", "{\"n\":1}")
        val history = listOf(ChatMessage(Role.SYSTEM, "SYNTHETIC_SYSTEM"), ChatMessage(Role.USER, "SYNTHETIC_USER"),
            ChatMessage(Role.ASSISTANT, "SYNTHETIC_ASSISTANT", toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, "SYNTHETIC_RECEIPT", toolCallId = call.id))
        CodexModelSession(ModelBinding("codex", "fixture", "fixture-config"), { bytes, _, _ ->
            packet = JSONObject(bytes.toString(Charsets.UTF_8))
            ModelTransportResponse(200, body = completed(JSONObject().put("output", JSONArray().put(message("SYNTHETIC_DONE")))))
        }).use { it.stream(input.copy(messages = history, requirement = ToolRequirement.AUTO)) {} }
        val rows = requireNotNull(packet).getJSONArray("input")
        assertEquals(listOf("message", "message", "message", "function_call", "function_call_output"),
            (0 until rows.length()).map { rows.getJSONObject(it).getString("type") })
        assertEquals(listOf("system", "user", "assistant"), (0..2).map { rows.getJSONObject(it).getString("role") })
        assertEquals(call.id, rows.getJSONObject(3).getString("call_id"))
        assertEquals(call.id, rows.getJSONObject(4).getString("call_id"))
    }

    private fun collect(model: ModelSession, value: ModelInput): List<ToolCall> {
        val events = mutableListOf<ChatStreamEvent>()
        model.stream(value, events::add)
        assertEquals(1, events.count { it == ChatStreamEvent.Done })
        return events.filterIsInstance<ChatStreamEvent.ToolCallDelta>().map { ToolCall(requireNotNull(it.id), requireNotNull(it.name), requireNotNull(it.arguments)) }
    }

    private fun withReceipt(value: ModelInput, call: ToolCall) = value.copy(requirement = ToolRequirement.AUTO,
        messages = value.messages + ChatMessage(Role.ASSISTANT, toolCalls = listOf(call)) +
            ChatMessage(Role.TOOL, "SYNTHETIC_RECEIPT", toolCallId = call.id) + ChatMessage(Role.USER, "SYNTHETIC_LATE_CONTEXT"))

    /** Independent protocol fixture: a leased RPC stays pending until its actual output or release. */
    private class PendingRpcFixture(private val fault: Fault, private val releaseSucceeds: Boolean = true,
                                    private var transientContinuation: Boolean = false) : AutoCloseable {
        private data class Pending(val callId: String, val request: String, val response: String, val userMessages: Set<String>)
        val wire = CopyOnWriteArrayList<JSONObject>()
        val releases = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<String>()
        val order = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<String>()
        private val pending = java.util.concurrent.ConcurrentHashMap<String, Pending>()
        private val released = mutableSetOf<String>()
        @Volatile var acquisitions = 0
            private set
        @Volatile var replayedCandidates = 0
            private set
        val pendingCount get() = pending.size
        val modelRequests get() = wire.filterNot { it.has("dots_release_tool_lease") }
        private val executor = Executors.newSingleThreadExecutor()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(5, TimeUnit.SECONDS).build()

        init {
            server.executor = executor
            server.createContext("/v1/responses") { exchange ->
                val reply = try {
                    check(exchange.requestMethod == "POST")
                    handle(JSONObject(exchange.requestBody.bufferedReader().use { it.readText() }))
                } catch (failure: Throwable) {
                    errors += failure.stackTraceToString()
                    500 to JSONObject().put("error", JSONObject().put("message", failure.message)).toString()
                }
                val bytes = reply.second.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(reply.first, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        fun session() = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "fixture-config"), { bytes, signal, _ -> post(bytes, signal) })

        fun post(bytes: ByteArray, signal: CancelSignal): ModelTransportResponse {
            val request = Request.Builder().url("http://127.0.0.1:" + server.address.port + "/v1/responses")
                .post(bytes.toRequestBody("application/json".toMediaType())).build()
            val call = client.newCall(request)
            signal.ensureActive()
            return signal.onCancel(call::cancel).use {
                call.execute().use { response -> ModelTransportResponse(response.code, response.headers.toMultimap(), response.body!!.string()) }
            }
        }

        private fun handle(packet: JSONObject): Pair<Int, String> {
            wire += JSONObject(packet.toString())
            if (packet.has("dots_release_tool_lease")) {
                check(packet.keySet() == setOf("dots_release_tool_lease"))
                val lease = packet.getString("dots_release_tool_lease")
                order += "release"
                releases += lease
                check(pending.containsKey(lease)) { "Released a lease that does not own a pending RPC" }
                if (!releaseSucceeds) return 503 to "{}"
                pending.remove(lease)
                released += lease
                return 200 to "{\"released\":true}"
            }
            order += "model"
            val lease = packet.getJSONObject("metadata").getString("dots_tool_lease")
            check(lease.matches(Regex("[0-9a-f]{32,}")))
            check(lease !in released) { "A rejected candidate lease was reused" }
            val rows = packet.getJSONArray("input").let { values -> (0 until values.length()).map(values::getJSONObject) }
            val outputs = rows.filter { it.optString("type") == "function_call_output" }
            val previous = pending[lease]
            if (previous != null) {
                if (outputs.none { it.optString("call_id") == previous.callId }) {
                    if (packet.toString() == previous.request) {
                        replayedCandidates++
                        return 200 to previous.response
                    }
                    return 409 to "{\"error\":{\"code\":\"pending_tool_output_missing\",\"message\":\"The previous RPC still needs its matching result\"}}"
                }
                val receipt = outputs.single { it.getString("call_id") == previous.callId }
                check(rows.any { it.optString("type") == "function_call" && it.optString("call_id") == previous.callId })
                if (transientContinuation) {
                    transientContinuation = false
                    return 200 to "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"ECONNRESET\",\"message\":\"read ECONNRESET\"}}}\n\n"
                }
                receipts += previous.callId
                pending.remove(lease)
                val addedUsers = userMessages(rows) - previous.userMessages
                val text = (listOf(receipt.getString("output")) + addedUsers).joinToString("\n")
                return 200 to completed(JSONObject().put("output", JSONArray().put(message(text))))
            }
            check(outputs.all { output ->
                val id = output.getString("call_id")
                id in receipts && rows.any { it.optString("type") == "function_call" && it.optString("call_id") == id }
            }) { "A new lease may replay completed history, never claim another lease's pending RPC" }
            acquisitions++
            val id = "call-" + acquisitions
            val call = JSONObject().put("type", "function_call").put("call_id", id).put("name", "lookup").put("arguments", "{\"n\":1}")
            val response = JSONObject().put("metadata", JSONObject(packet.getJSONObject("metadata").toString())).put("output", JSONArray().put(call))
            var envelope: JSONObject? = response
            if (acquisitions == 1) when (fault) {
                Fault.SCHEMA -> call.put("arguments", "{\"n\":\"invalid\"}")
                Fault.ARGUMENT_JSON -> call.put("arguments", "{\"n\":")
                Fault.CALL_FIELD -> call.remove("call_id")
                Fault.DUPLICATE_ID -> response.getJSONArray("output").put(JSONObject(call.toString()))
                Fault.UNKNOWN_TOOL -> call.put("name", "undeclared_tool")
                Fault.MISSING_RESPONSE -> envelope = null
                Fault.MISSING_OUTPUT -> response.remove("output")
                Fault.FOREIGN_LEASE -> response.getJSONObject("metadata").put("dots_tool_lease", "f".repeat(32))
                Fault.NONE -> Unit
            }
            val reply = completed(envelope)
            pending[lease] = Pending(id, packet.toString(), reply, userMessages(rows))
            return 200 to reply
        }

        private fun userMessages(rows: List<JSONObject>): Set<String> = rows.filter {
            it.optString("type") == "message" && it.optString("role") == "user"
        }.map { row -> row.getJSONArray("content").let { parts -> (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") } } }.toSet()

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    companion object {
        private fun message(text: String) = JSONObject().put("type", "message").put("content", JSONArray().put(
            JSONObject().put("type", "output_text").put("text", text)))
        private fun completed(response: JSONObject?): String = "data: " + JSONObject()
            .put("type", "response.completed").apply { response?.let { put("response", it) } } + "\n\n"
    }
}
