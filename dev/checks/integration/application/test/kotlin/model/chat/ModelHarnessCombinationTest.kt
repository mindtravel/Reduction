package com.mindtravel.reduction.checks.application.model.chat

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.plugin.model.support.CompletionsModelSession

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.objects
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelLoop
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelResponseCollector
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.AfterClass
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.net.InetSocketAddress
import java.net.HttpURLConnection
import java.net.URI
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real production model sessions and the shared Harness, with an independently strict HTTP provider. */
class ModelHarnessCombinationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val tool = ToolSpec("lookup", "Read synthetic inventory", "topic", "Synthetic item")
    private val question = ChatMessage(Role.USER, "Read ITEM_73 through lookup and answer from its receipt.")
    private fun input(requirement: ToolRequirement = ToolRequirement.AUTO) =
        ModelInput(listOf(question), if (requirement == ToolRequirement.NONE) emptyList() else listOf(tool), requirement = requirement)

    private data class Reply(val body: String, val status: Int = 200)
    private class Provider(val responder: (JSONObject, Int) -> Reply) : AutoCloseable {
        val wire: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
        val statuses: MutableList<Int> = Collections.synchronizedList(mutableListOf())
        private val executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "model-combination-provider").apply { isDaemon = true }
        }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url: String get() = "http://127.0.0.1:${server.address.port}"
        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                val packet = JSONObject(exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() })
                val number = synchronized(wire) { wire += JSONObject(packet.toString()); wire.size }
                // Independent provider rule: the adapter's capability implementation is not consulted.
                val illegal = exchange.requestURI.path == "/chat/completions" &&
                    packet.optJSONObject("thinking")?.optString("type") != "disabled" &&
                    packet.optString("tool_choice") == "required"
                val response = if (illegal) Reply("""{"error":{"type":"invalid_request_error","message":"Thinking mode does not support this tool_choice"}}""", 400)
                    else responder(packet, number)
                statuses += response.status
                val bytes = response.body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", if (response.status == 200) "text/event-stream" else "application/json")
                try {
                    exchange.sendResponseHeaders(response.status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                } catch (_: java.io.IOException) { /* Cancellation may close the transport first. */ }
                finally { exchange.close() }
            }
            server.start()
        }
        fun post(packet: JSONObject, path: String = "/chat/completions", signal: CancelSignal = CancelSignal()): Pair<Int, String> {
            signal.ensureActive()
            val connection = URI(url + path).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 3000
            connection.readTimeout = 5000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            try {
                connection.outputStream.use { it.write(packet.toString().toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                    .bufferedReader().use { it.readText() }
                return code to text
            } finally { connection.disconnect() }
        }
        override fun close() { server.stop(0); executor.shutdownNow() }
    }

    private fun completion(
        name: String? = "lookup", id: String = "call-73", arguments: String = """{"topic":"ITEM_73"}""",
        answer: String = "", reasoning: String = "PRIVATE_STATE_73", done: Boolean = true, duplicate: Boolean = false
    ): Reply {
        val delta = JSONObject()
        if (name != null) {
            val call = JSONObject().put("index", 0).put("id", id).put("function", JSONObject().put("name", name).put("arguments", arguments))
            val calls = JSONArray().put(call)
            if (duplicate) calls.put(JSONObject(call.toString()).put("index", 1))
            delta.put("tool_calls", calls).put("reasoning_content", reasoning)
        } else delta.put("content", answer)
        val frame = JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", delta)
            .put("finish_reason", if (name == null) "stop" else "tool_calls")))
        return Reply("data: $frame\n\n" + if (done) "data: [DONE]\n\n" else "")
    }

    private fun deepSeek(provider: Provider, mode: String? = null, identity: String = "deepseek", model: String = "fixture-flash"): ModelSession {
        val fields = JSONObject()
        if (mode != null) fields.put("thinking", JSONObject().put("type", mode))
        val http = ModelHttp(OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build(), provider.url)
        return CompletionsModelSession(ModelBinding(identity, model, "fixture-config-$mode"), http, "synthetic-key", ModelPluginOptions(identity, fields), capabilities = com.mindtravel.reduction.runtime.model.ModelCapabilities.host)
    }

    private fun session(provider: Provider, id: String): ModelSession = deepSeek(provider, identity = id)

    @Test fun oneGenericHarnessExecutesTheSameReceiptFlowWithDeepSeek() {
        // Read the capable providers from the catalogue so a new one needs no edit here.
        val providers = ModelPlugins.providers.filter { it.thinking && it.reasoningContent }.map { it.id }
        assertTrue(providers.isNotEmpty())
        for (id in providers) {
            val file = File(temporary.newFolder(), "receipt.txt")
            Provider { packet, number ->
                if (number == 1) {
                    completion()
                } else {
                    check(number == 2)
                    val messages = packet.getJSONArray("messages")
                    check(messages.getJSONObject(1).getString("reasoning_content") == "PRIVATE_STATE_73")
                    val result = messages.getJSONObject(2)
                    check(result.getString("tool_call_id") == "call-73")
                    val receipt = result.getString("content")
                    check(receipt == "HOST_RECEIPT_73" && file.readText() == receipt)
                    completion(name = null, answer = receipt)
                }
            }.use { provider ->
                session(provider, id).use { model ->
                    var executions = 0
                    var completed: String? = null
                    val actualTools = object : HarnessTools {
                        override fun declarations() = listOf(tool)
                        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                            check(call.name == "lookup" && JSONObject(call.arguments).getString("topic") == "ITEM_73")
                            executions++; file.writeText("HOST_RECEIPT_73")
                            return HarnessToolResult(file.readText(), true)
                        }
                    }
                    val hooks = object : HarnessHooks {
                        override fun onCompleted(text: String) { completed = text }
                        override fun onFailed(message: String) { fail(message) }
                    }
                    ModelLoop(model, actualTools, hooks, networkAttempts = 1, pause = {}).run(input())
                    assertEquals(id, 1, executions); assertEquals("HOST_RECEIPT_73", completed)
                    assertEquals(listOf(200, 200), provider.statuses.toList())
                    assertEquals("HOST_RECEIPT_73", file.readText())
                    observe(JSONObject().put("case", "shared-loop").put("provider", id).put("httpCalls", provider.wire.size)
                        .put("wire", JSONArray(provider.wire.toList())).put("toolExecutions", executions)
                        .put("receiptReadback", file.readText()).put("answer", completed))
                }
            }
        }
    }

    @Test fun aToolFreeFinalReplyKeepsThePreviousActualReceiptAndModelState() {
        Provider { packet, number ->
            if (number == 1) completion() else {
                check(!packet.has("tools") && !packet.has("tool_choice"))
                val rows = packet.getJSONArray("messages")
                check(rows.getJSONObject(1).getString("reasoning_content") == "PRIVATE_STATE_73")
                check(rows.getJSONObject(2).getString("content") == "LIMIT_RECEIPT_73")
                completion(name = null, answer = "LIMIT_RECEIPT_73")
            }
        }.use { provider ->
            deepSeek(provider).use { model ->
                var executions = 0
                var finalAnswer: String? = null
                val tools = object : HarnessTools {
                    override fun declarations() = listOf(tool)
                    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                        executions++; return HarnessToolResult("LIMIT_RECEIPT_73", true)
                    }
                }
                val initial = input()
                val response = ModelResponseCollector.collect(model, initial)
                val call = response.calls.single()
                val actual = tools.execute(call, "actual-execution", "actual-request")
                val finalInput = initial.copy(tools = emptyList(), requirement = ToolRequirement.NONE,
                    messages = initial.messages + ChatMessage(Role.ASSISTANT, response.content, response.calls) +
                        ChatMessage(Role.TOOL, actual.text, toolCallId = call.id))
                finalAnswer = ModelResponseCollector.collect(model, finalInput).content
                assertEquals(1, executions); assertEquals("LIMIT_RECEIPT_73", finalAnswer); assertEquals(2, provider.wire.size)
                observe(JSONObject().put("case", "tool-free-final").put("httpCalls", provider.wire.size)
                    .put("toolExecutions", executions).put("answer", finalAnswer).put("statePreserved", true))
            }
        }
    }

    @Test fun strictProviderRejectsTheOriginalIllegalCombinationWhileAllNineConfiguredCombinationsSucceed() {
        Provider { _, _ -> completion() }.use { strict ->
            val original = JSONObject().put("model", "fixture-flash").put("tool_choice", "required").put("tools", JSONArray())
            val rejected = strict.post(original)
            assertEquals(400, rejected.first)
            assertTrue(rejected.second.contains("Thinking mode"))
        }
        for (mode in listOf(null, "enabled", "disabled")) for (requirement in ToolRequirement.entries) {
            Provider { _, _ -> if (requirement == ToolRequirement.NONE) completion(name = null, answer = "NO_TOOL_73") else completion() }.use { provider ->
                deepSeek(provider, mode).use { session ->
                    val request = input(requirement)
                    val plan = session.negotiate(request)
                    val actual = ModelResponseCollector.collect(session, request)
                    assertEquals(listOf(200), provider.statuses.toList())
                    val wire = provider.wire.single()
                    if (mode == null) assertFalse(wire.has("thinking")) else assertEquals(mode, wire.getJSONObject("thinking").getString("type"))
                    val expected = when {
                        requirement == ToolRequirement.NONE -> ToolEnforcement.NONE
                        requirement == ToolRequirement.AUTO -> ToolEnforcement.AUTO
                        mode == "disabled" -> ToolEnforcement.NATIVE_REQUIRED
                        else -> ToolEnforcement.HOST_VALIDATED
                    }
                    assertEquals(expected, plan.enforcement)
                    if (requirement == ToolRequirement.NONE) {
                        assertFalse(wire.has("tools") || wire.has("tool_choice"))
                        assertTrue(actual.calls.isEmpty()); assertEquals("NO_TOOL_73", actual.content)
                    } else {
                        assertEquals(if (expected == ToolEnforcement.NATIVE_REQUIRED) "required" else "auto", wire.getString("tool_choice"))
                        assertEquals("lookup", actual.calls.single().name)
                    }
                    observe(JSONObject().put("case", "capability").put("mode", mode ?: "default").put("requirement", requirement.name)
                        .put("plan", plan.enforcement.name).put("wire", wire).put("http", provider.statuses)
                        .put("calls", JSONArray(actual.calls.map(ToolCall::toJson))).put("content", actual.content))
                }
            }
        }
    }

    @Test fun opaqueContinuationRestoresOnlyItsBoundCallsAndRejectsForeignOrChangedIdentityBeforeHttp() {
        Provider { packet, number ->
            if (number == 1) completion()
            else {
                val message = packet.getJSONArray("messages").getJSONObject(1)
                check(message.getString("reasoning_content") == "PRIVATE_STATE_73")
                check(packet.getJSONArray("messages").getJSONObject(2).getString("tool_call_id") == "call-73")
                completion(name = null, answer = "RESTORED_73")
            }
        }.use { provider ->
            val first = deepSeek(provider)
            val response = ModelResponseCollector.collect(first, input())
            val state = requireNotNull(first.exportContinuation())
            assertFalse(state.toString().contains("PRIVATE_STATE_73"))
            first.close(); first.close()
            val closed = assertThrows(ModelFailure::class.java) { first.stream(input()) {} }
            assertEquals(ModelFailureKind.CLOSED, closed.kind)
            val next = input().copy(messages = listOf(question, ChatMessage(Role.ASSISTANT, toolCalls = response.calls),
                ChatMessage(Role.TOOL, "RECEIPT_73", toolCallId = "call-73")))
            deepSeek(provider).use { restored ->
                restored.importContinuation(state)
                assertEquals("RESTORED_73", ModelResponseCollector.collect(restored, next).content)
            }
            for (foreign in listOf(deepSeek(provider, identity = "other"), deepSeek(provider, model = "other-model"), deepSeek(provider, mode = "enabled"))) foreign.use {
                val mismatch = assertThrows(ModelFailure::class.java) { it.importContinuation(state) }
                assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, mismatch.kind)
            }
            deepSeek(provider).use { changed ->
                changed.importContinuation(state)
                val altered = next.copy(messages = listOf(question, ChatMessage(Role.ASSISTANT,
                    toolCalls = listOf(ToolCall("call-73", "lookup", """{"topic":"OTHER"}"""))), next.messages.last()))
                assertEquals(ModelFailureKind.CONTINUATION_MISMATCH,
                    assertThrows(ModelFailure::class.java) { changed.stream(altered) {} }.kind)
            }
            assertEquals(2, provider.wire.size)
            observe(JSONObject().put("case", "opaque-continuation").put("httpCalls", provider.wire.size)
                .put("restored", true).put("foreignRejected", 3).put("changedCallRejected", true).put("closedRejected", true))
        }
    }

    @Test fun incompleteResponsesNeverExecuteAToolOrCommitCandidateContinuation() {
        Provider { _, number -> completion(id = "call-$number", reasoning = "STATE_$number", done = number == 1) }.use { provider ->
            deepSeek(provider).use { session ->
                val first = ModelResponseCollector.collect(session, input())
                val accepted = requireNotNull(session.exportContinuation()).payload
                val executions = AtomicInteger()
                val tools = object : HarnessTools {
                    override fun declarations() = listOf(tool)
                    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                        executions.incrementAndGet(); return HarnessToolResult("unexpected", true)
                    }
                }
                val transcript = input().copy(messages = listOf(question, ChatMessage(Role.ASSISTANT, toolCalls = first.calls),
                    ChatMessage(Role.TOOL, "RECEIPT_73", toolCallId = "call-1")))
                assertThrows(Exception::class.java) { ModelLoop(session, tools, networkAttempts = 1, pause = {}).run(transcript) }
                assertEquals(0, executions.get())
                assertEquals(accepted, session.exportContinuation()!!.payload)
                assertEquals(2, provider.wire.size)
                observe(JSONObject().put("case", "truncated").put("httpCalls", provider.wire.size)
                    .put("toolExecutions", executions.get()).put("priorStateRetained", true))
            }
        }
    }

    @Test fun invalidProviderOutputNeverReachesTheHostToolPort() {
        val perCall = setOf("bad-json", "missing-required", "wrong-type")
        val cases = mapOf(
            "unknown" to completion(name = "not_declared"),
            "duplicate" to completion(duplicate = true),
            "bad-json" to completion(arguments = "{broken"),
            "missing-required" to completion(arguments = "{}"),
            "wrong-type" to completion(arguments = """{"topic":17}""")
        )
        for ((name, reply) in cases) Provider { _, number ->
            if (name in perCall) completion(id = "call-$number", arguments = when (name) {
                "bad-json" -> "{broken"
                "missing-required" -> "{}"
                else -> """{"topic":17}"""
            }) else reply
        }.use { provider ->
            deepSeek(provider).use { session ->
                var executions = 0
                var rejected = false
                val appended = mutableListOf<ChatMessage>()
                val receipts = mutableListOf<Pair<String, String>>()
                val tools = object : HarnessTools {
                    override fun declarations() = listOf(tool)
                    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                        executions++; return HarnessToolResult("unexpected", true)
                    }
                }
                val hooks = object : HarnessHooks {
                    override fun onFailed(message: String) { rejected = true }
                    override fun messageAppended(message: ChatMessage, kind: String, id: String, callId: String?) {
                        appended += message
                        if (message.role == Role.TOOL) receipts += requireNotNull(callId) to message.content.orEmpty()
                    }
                }
                try { ModelLoop(session, tools, hooks, networkAttempts = 1).run(input()) }
                catch (_: ModelFailure) { rejected = true }
                assertTrue(name, rejected); assertEquals(name, 0, executions)
                val requests = if (name in perCall) ModelLoop.INVALID_CALL_RETRIES + 1 else 1
                assertEquals(name, requests, provider.wire.size)
                val expected = when (name) {
                    "bad-json" -> "工具执行失败：参数不是完整的 JSON 对象。没有执行"
                    "missing-required" -> "工具执行失败：缺少必填字段 topic。没有执行"
                    else -> "工具执行失败：字段 topic 类型应为 string。没有执行"
                }
                if (name in perCall) {
                    assertEquals(name, ModelLoop.INVALID_CALL_RETRIES, receipts.size)
                    val declaration = "\n必填字段：topic；字段类型：topic=string"
                    assertEquals(name, listOf(expected, expected + declaration, expected), receipts.map { it.second })
                    assertTrue(name, provider.wire.last().getJSONArray("messages").objects().any {
                        it.optString("role") == "tool" && it.optString("content") == expected
                    })
                } else assertTrue(name, receipts.isEmpty())
                val continuation = session.exportContinuation()
                if (name !in perCall) assertNull(name, continuation)
                val continuedCalls = continuation?.let { state ->
                    val calls = JSONObject(state.payload).getJSONArray("calls")
                    (0 until calls.length()).map { calls.getJSONObject(it).getJSONObject("call").getString("id") }.toSet()
                }.orEmpty()
                val appendedCalls = appended.filter { it.role == Role.ASSISTANT }.flatMap { it.toolCalls }.map { it.id }.toSet()
                val stateCommittedConsistently = continuation != null && receipts.isNotEmpty() &&
                    receipts.all { (callId, _) -> callId in appendedCalls && callId in continuedCalls }
                observe(JSONObject().put("case", "invalid-output").put("fault", name).put("toolExecutions", executions)
                    .put("rejected", rejected).put("httpCalls", provider.wire.size)
                    .put("answeredInvalidCalls", receipts.size).put("toolResultAnswered", receipts.isNotEmpty())
                    .put("sessionContinued", provider.wire.size > 1)
                    .put("candidateStateCommitted", continuation != null)
                    .put("stateCommittedConsistently", stateCommittedConsistently)
                    .put("boundExceededRejected", rejected && provider.wire.size == ModelLoop.INVALID_CALL_RETRIES + 1 &&
                        receipts.size == ModelLoop.INVALID_CALL_RETRIES))
            }
        }
    }

    @Test fun unsupportedOptionsAndPreCancelledCallsNeverOpenHttp() {
        Provider { _, _ -> completion() }.use { provider ->
            for (options in listOf(JSONObject().put("unknown_option", true), JSONObject().put("reasoning_effort", "medium"))) {
                val invalid = CompletionsModelSession(ModelBinding("deepseek", "fixture-flash", "invalid"),
                    ModelHttp(baseUrl = provider.url), "synthetic-key", ModelPluginOptions("deepseek", options), capabilities = com.mindtravel.reduction.runtime.model.ModelCapabilities.host)
                invalid.use { assertEquals(ModelFailureKind.UNSUPPORTED, assertThrows(ModelFailure::class.java) { it.stream(input()) {} }.kind) }
            }
            val signal = CancelSignal().apply { cancel() }
            deepSeek(provider).use { session ->
                assertThrows(java.util.concurrent.CancellationException::class.java) { session.stream(input().copy(cancellation = signal)) {} }
            }
            assertEquals(0, provider.wire.size)
            observe(JSONObject().put("case", "preflight").put("httpCalls", provider.wire.size).put("unsupportedRejected", true).put("cancelledRejected", true))
        }
    }

    @Test fun cancellingAnActualHeldHttpResponseStopsBeforeAnyHostToolExecutes() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Provider { _, _ ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            completion()
        }.use { provider ->
            val model = deepSeek(provider)
            val signal = CancelSignal()
            val executions = AtomicInteger()
            val tools = object : HarnessTools {
                override fun declarations() = listOf(tool)
                override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                    executions.incrementAndGet(); return HarnessToolResult("unexpected", true)
                }
            }
            val run = FutureTask { ModelLoop(model, tools, networkAttempts = 1).run(input().copy(cancellation = signal)) }
            val thread = Thread(run, "model-combination-cancel").apply { isDaemon = true; start() }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                signal.cancel()
                val failure = assertThrows(ExecutionException::class.java) { run.get(3, TimeUnit.SECONDS) }
                assertTrue(failure.cause is java.util.concurrent.CancellationException)
                assertEquals(0, executions.get())
                assertNull(model.exportContinuation())
                assertEquals(1, provider.wire.size)
                observe(JSONObject().put("case", "cancel-held-http").put("httpCalls", 1).put("toolExecutions", 0)
                    .put("requestTerminated", true).put("candidateStateCommitted", false))
            } finally {
                release.countDown(); model.close(); model.close(); thread.join(3000)
            }
        }
    }

    companion object {
        private val observations: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
        private fun observe(row: JSONObject) { observations += row }
        @JvmStatic @AfterClass fun verifyObservations() {
            val repository = System.getProperty("reduction.repository")
                ?: File(requireNotNull(System.getProperty("reduction.webAssets"))).parentFile.parentFile.parent
            // The documented state machine is checked here, in the test process, instead of
            // leaving a JSON receipt for a second Gradle task to read.
            val directory = Files.createTempDirectory("model-harness-observations").toFile()
            try {
                val observed = File(directory, "observed.json")
                observed.writeText(JSONObject().put("schema", 1).put("contract", "model-harness-boundary")
                    .put("observations", JSONArray(observations.toList())).toString(2))
                val process = ProcessBuilder("node",
                    File(repository, "dev/checks/plugin/model/model-combinations.mjs").path,
                    "--observed", observed.path).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() != 0) fail("Model/harness documented-machine check failed:\n$output")
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
