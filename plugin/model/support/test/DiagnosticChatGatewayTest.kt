package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.model.RoutingChatGateway
import com.mindtravel.reduction.runtime.model.DiagnosticChatGateway

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.http.DiagnosticModelData
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest





import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.diagnostics.DiagnosticVerifier
import com.mindtravel.reduction.runtime.http.ModelHttp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class DiagnosticChatGatewayTest {
    @Test fun realSessionLinksItsToolExecutionToTheModelRequestThatProducedIt() = withPlannedConversation { log, root, readback ->
        var executions = 0
        val tool = object : com.mindtravel.reduction.runtime.loading.tool.ChatTool {
            override val spec = ToolSpec("fixture_echo", "Return the supplied value", "value", "value to echo")
            override fun execute(argumentsJson: String): String {
                executions++
                return "echo:" + JSONObject(argumentsJson).getString("value")
            }
        }
        val registry = com.mindtravel.reduction.runtime.tool.registry.ToolRegistry(listOf(tool), diagnostic = root)
        val requests = mutableListOf<ChatRequest>()
        val gateway = DiagnosticChatGateway(object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                requests += request
                when (requests.size) {
                    1 -> {
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "model-call-1", "fixture_echo", "{\"summary\":\"Read fixture\",\"value\":\"payload\"}"))
                        onEvent(ChatStreamEvent.Finished("tool_calls"))
                    }
                    2 -> {
                        val result = request.messages.last { it.role == Role.TOOL }
                        assertEquals("model-call-1", result.toolCallId)
                        assertEquals("echo:payload", result.content)
                        onEvent(ChatStreamEvent.Content("saved reply"))
                        onEvent(ChatStreamEvent.Finished("stop"))
                    }
                    else -> fail("Unexpected third model request")
                }
                onEvent(ChatStreamEvent.Done)
            }
        })
        val messages = listOf(ChatMessage(Role.USER, "hello"))
        var answer: String? = null
        com.mindtravel.reduction.runtime.chat.ChatSession(gateway, networkAttempts = 1, pause = {}).run(
            ChatRequest("", "fixture", messages, registry.specs(), modelPlugin = "fixture", diagnostic = root,
                diagnosticSources = DiagnosticMaterials.snapshot(messages, "conversation_message", "fixture-input")),
            registry, object : com.mindtravel.reduction.runtime.chat.ChatCallbacks {
                override fun onToken(text: String) = Unit
                override fun onToolStarted(name: String, summary: String, arguments: String) = Unit
                override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) {
                    assertTrue(success); assertEquals("echo:payload", result)
                }
                override fun onCompleted(text: String) { answer = text; completeReply(root) }
                override fun onFailed(message: String) = fail(message)
            })
        assertEquals(1, executions)
        assertEquals("saved reply", answer)
        assertEquals(2, requests.size)
        val recorded = rows(log, root.traceId)
        val modelRequests = recorded.filter { it.first.getString("eventType") == "model.request" }
        assertEquals(2, modelRequests.size)
        val firstRequestId = modelRequests[0].first.getJSONObject("businessRefs").getString("requestId")
        val secondRequestId = modelRequests[1].first.getJSONObject("businessRefs").getString("requestId")
        assertNotEquals(firstRequestId, secondRequestId)
        assertEquals(firstRequestId, requests[0].diagnosticRequestId)
        assertEquals(secondRequestId, requests[1].diagnosticRequestId)
        val dispatch = recorded.single { it.first.getString("eventType") == "model.tool.dispatched" }
        val invocation = recorded.single { it.first.getString("eventType") == "tool.requested" }
        val result = recorded.single { it.first.getString("eventType") == "model.tool.result" }
        val executionId = invocation.first.getJSONObject("businessRefs").getString("executionCallId")
        for (event in listOf(dispatch, invocation, result)) {
            val refs = event.first.getJSONObject("businessRefs")
            assertEquals(firstRequestId, refs.getString("requestId"))
            assertEquals("model-call-1", refs.getString("modelCallId"))
            assertEquals(executionId, refs.getString("executionCallId"))
        }
        assertEquals("model-call-1", dispatch.second.getString("callId"))
        assertEquals("model-call-1", result.second.getString("callId"))
        assertEquals("echo:payload", result.second.getString("text"))
        val materials = modelRequests[1].second.getJSONArray("materials")
        assertTrue((0 until materials.length()).map(materials::getJSONObject).any {
            it.optString("source") == "model_response" && it.optString("sourceId") == firstRequestId })
        assertTrue((0 until materials.length()).map(materials::getJSONObject).any {
            it.optString("source") == "tool_result" && it.optString("sourceId") == executionId && it.optString("modelCallId") == "model-call-1" })
        val report = DiagnosticVerifier(log).verify(root.traceId, readback)
        assertTrue(report.toString(2), report.getBoolean("complete"))
    }

    @Test fun removingEveryModelEventCannotHideAnObservedExecutionPlan() = withPlannedConversation { log, root, readback ->
        completeModel(log, root, "planned-request-1")
        completeReply(root)
        assertTrue(DiagnosticVerifier(log).verify(root.traceId, readback).toString(2),
            DiagnosticVerifier(log).verify(root.traceId, readback).getBoolean("complete"))
        val source = log.readTraceReport(root.traceId)
        source.put("events", selectEvents(source.getJSONArray("events")) { !it.getString("eventType").startsWith("model.") })
        val report = DiagnosticVerifier(log).verifySnapshot(source, readback)
        assertFalse("An entire missing model subtree must remain visible through its plan: $report", report.getBoolean("complete"))
        assertTrue(source.getJSONArray("events").let { entries -> (0 until entries.length()).any {
            entries.getJSONObject(it).getString("eventType") == "execution.model.planned" } })
    }

    @Test fun oneCompletedRequestCannotStandInForAnotherPlannedInvocation() = withPlannedConversation { log, root, readback ->
        completeModel(log, root, "planned-request-1")
        completeModel(log, root, "planned-request-2")
        completeReply(root)
        val intact = DiagnosticVerifier(log).verify(root.traceId, readback)
        assertTrue(intact.toString(2), intact.getBoolean("complete"))
        val source = log.readTraceReport(root.traceId)
        source.put("events", selectEvents(source.getJSONArray("events")) { row ->
            !(row.getString("eventType").startsWith("model.") && row.getJSONObject("businessRefs").optString("requestId") == "planned-request-2")
        })
        val partial = DiagnosticVerifier(log).verifySnapshot(source, readback)
        assertFalse("The first request cannot satisfy the second request identity: $partial", partial.getBoolean("complete"))
    }

    @Test fun preparationFailureKeepsItsOriginalExceptionWithoutClaimingAnInvocation() = withPlannedConversation { log, root, readback ->
        val failure = IllegalStateException("message source unavailable", java.io.IOException("fixture source interrupted"))
        val messages = object : AbstractList<ChatMessage>() {
            override val size = 1
            override fun get(index: Int): ChatMessage = throw failure
        }
        var invoked = false
        val gateway = DiagnosticChatGateway(object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) { invoked = true }
        })
        val observed = runCatching { gateway.stream(ChatRequest("", "fixture", messages, emptyList(),
            modelPlugin = "fixture", diagnostic = root, diagnosticRequestId = "aborted-request")) {} }.exceptionOrNull()
        assertSame(failure, observed)
        assertFalse(invoked)
        val recorded = rows(log, root.traceId)
        val plan = recorded.single { it.first.getString("eventType") == "execution.model.planned" }
        val aborted = recorded.single { it.first.getString("eventType") == "execution.model.aborted" }
        assertEquals("aborted-request", plan.first.getJSONObject("businessRefs").getString("requestId"))
        assertEquals(plan.first.getJSONObject("businessRefs").getString("requestId"), aborted.second.getString("requestId"))
        assertFalse(aborted.second.getBoolean("invocationStarted"))
        assertEquals("gateway.prepare", aborted.second.getString("boundary"))
        assertTrue(aborted.second.getJSONArray("exception").toString().contains("fixture source interrupted"))
        assertFalse(recorded.any { it.first.getString("eventType") in setOf("model.request", "model.response") })
        root.event("chat.failed", JSONObject().put("detail", "message source unavailable"), "failed")
        val report = DiagnosticVerifier(log).verify(root.traceId, readback)
        assertTrue(report.toString(2), report.getBoolean("complete"))
        assertEquals("chat.failed", report.getString("businessOutcome"))
    }

    private fun withPlannedConversation(work: (DiagnosticLog, com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan, (JSONObject) -> JSONObject) -> Unit) {
        val folder = Files.createTempDirectory("diagnostic-planned-").toFile()
        try { DiagnosticLog(folder, build = "fixture").use { log ->
            val root = log.span("planned-conversation", "conversation", JSONObject()
                .put("conversationId", "fixture-conversation").put("originMessageId", "fixture-input"))
            root.event("trace.started", JSONObject().put("profile", "text_chat").put("profileVersion", 2)
                .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false).put("modelExpected", true)))
            val input = root.child("conversation.input", JSONObject().put("inputAttemptId", "fixture-input-attempt").put("messageId", "fixture-input"))
            input.event("conversation.input.submitted", JSONObject().put("raw", "hello").put("shown", "hello").put("attachments", JSONArray()))
            input.event("conversation.input.persisted", JSONObject().put("text", "hello").put("messageId", "fixture-input").put("attachments", JSONArray()), "ok")
            val history = File(folder, "business-history.json").apply { writeText(JSONObject()
                .put("fixture-input", "hello").put("fixture-reply", "saved reply").toString()) }
            val readback: (JSONObject) -> JSONObject = { request ->
                val data = request.getJSONObject("data")
                val stored = JSONObject(history.readText())
                val id = data.getString("messageId")
                val expected = if (request.getString("eventType") == "conversation.input.persisted") data.getString("text") else data.getString("content")
                JSONObject().put("verified", stored.optString(id) == expected)
                    .put("evidence", JSONObject().put("kind", "fixture_business_readback").put("messageId", id).put("content", stored.optString(id)))
            }
            work(log, root, readback)
        } } finally { folder.deleteRecursively() }
    }

    private fun completeModel(log: DiagnosticLog, root: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan, id: String) {
        val messages = listOf(ChatMessage(Role.USER, "hello"))
        DiagnosticChatGateway(object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                val recorded = rows(log, root.traceId)
                assertEquals(1, recorded.count { it.first.getString("eventType") == "execution.model.planned" &&
                    it.first.getJSONObject("businessRefs").getString("requestId") == id })
                onEvent(ChatStreamEvent.Content("saved reply"))
                onEvent(ChatStreamEvent.Finished("stop")); onEvent(ChatStreamEvent.Done)
            }
        }).stream(ChatRequest("", "fixture", messages, emptyList(), modelPlugin = "fixture", diagnostic = root,
            diagnosticRequestId = id, diagnosticSources = DiagnosticMaterials.snapshot(messages, "fixture_message", "fixture-input"))) {}
    }

    private fun completeReply(root: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan) {
        root.event("conversation.reply.persisted", JSONObject().put("messageId", "fixture-reply").put("content", "saved reply").put("at", 10L)
            .put("displayedContentDigest", DiagnosticMaterials.digest("saved reply")).put("digestScope", "original_displayed_text"), "ok")
        root.event("chat.completed", JSONObject().put("detail", ""), "ok")
    }

    private fun selectEvents(events: JSONArray, retain: (JSONObject) -> Boolean): JSONArray =
        JSONArray((0 until events.length()).map(events::getJSONObject).filter(retain))

    @Test fun canonicalTransportDigestIgnoresJsonObjectOrderButPreservesArrayOrder() {
        val first = JSONObject().put("z", JSONArray().put(1).put(2)).put("nested", JSONObject().put("b",2).put("a",1))
        val reordered = JSONObject().put("nested",JSONObject().put("a",1).put("b",2)).put("z",JSONArray().put(1).put(2))
        assertEquals(DiagnosticModelData.requestDigest(first), DiagnosticModelData.requestDigest(reordered))
        reordered.put("z",JSONArray().put(2).put(1))
        assertNotEquals(DiagnosticModelData.requestDigest(first), DiagnosticModelData.requestDigest(reordered))
    }

    @Test fun cancellationIsOnlyConfirmedAfterGatewayActuallyReturnsAndUsesOneTerminal() {
        val folder = Files.createTempDirectory("diagnostic-cancel-").toFile()
        val log = DiagnosticLog(folder)
        try {
            val trace = log.span("cancel-model", "conversation")
            val signal = com.mindtravel.reduction.runtime.api.CancelSignal()
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val gateway = DiagnosticChatGateway(object : TestChatGateway() {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                    onEvent(ChatStreamEvent.Content("received-before-cancel"))
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    request.cancellation.ensureActive()
                }
            })
            val task = FutureTask { runCatching { gateway.stream(ChatRequest("","fixture",listOf(ChatMessage(Role.USER,"hello")),
                emptyList(),modelPlugin="fixture",cancellation=signal,diagnostic=trace)) {} }.exceptionOrNull() }
            Thread(task,"diagnostic-cancel-model-test").apply { isDaemon=true;start() }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                signal.cancel()
                val pending = rows(log, trace.traceId)
                assertEquals(1,pending.count { it.first.getString("eventType") == "cancellation.requested" })
                assertFalse(pending.any { it.first.getString("eventType") in setOf("cancellation.observed","model.response") })
            } finally { release.countDown() }
            assertTrue(task.get(5,TimeUnit.SECONDS) is java.util.concurrent.CancellationException)
            val events = rows(log,trace.traceId)
            val terminal = events.single { it.first.getString("eventType")=="model.response" }
            assertEquals("cancelled",terminal.first.getString("outcome"))
            assertEquals("received-before-cancel",terminal.second.getString("content"))
            assertFalse(terminal.second.getBoolean("streamComplete"))
            assertEquals(1,events.count { it.first.getString("eventType")=="cancellation.observed" })
            assertEquals(events.single { it.first.getString("eventType")=="model.request" }.first.getJSONObject("businessRefs").getString("requestId"),
                terminal.first.getJSONObject("businessRefs").getString("requestId"))
        } finally { log.close(); folder.deleteRecursively() }
    }

    @Test fun chineseHttpRequestUsesActualUtf8BytesAndKeepsSecretsOutOfTheDiagnosticProjection() {
        val folder = Files.createTempDirectory("diagnostic-chinese-http-").toFile()
        val raw = CopyOnWriteArrayList<ByteArray>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            raw.add(exchange.requestBody.readBytes())
            val chunk = JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
                .put("delta", JSONObject().put("content", "好")).put("finish_reason", "stop")))
            val response = ("data: $chunk\n\ndata: [DONE]\n\n").toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val log = DiagnosticLog(folder, build = "fixture")
            val trace = log.span("chinese-http", "conversation")
            val messages = listOf(ChatMessage(Role.USER, "中文请求🙂", images = emptyList()))
            val gateway = DiagnosticChatGateway(CompletionsGateway(ModelHttp(baseUrl = "http://127.0.0.1:${server.address.port}", optionalKey = true)))
            val events = mutableListOf<ChatStreamEvent>()
            gateway.stream(ChatRequest("fixture-secret-879", "deepseek-flash", messages, emptyList(), modelPlugin = "deepseek",
                diagnostic = trace, diagnosticSources = DiagnosticMaterials.snapshot(messages, "fixture_message", "fixture-input")),
                events::add)
            server.stop(0)
            val bytes = raw.single()
            val text = String(bytes, Charsets.UTF_8)
            assertTrue(text.contains("中文请求🙂"))
            val wire = rows(log, trace.traceId).single { it.first.getString("eventType") == "model.wire.request" }.second
            assertEquals(bytes.size, wire.getInt("serializedBytes"))
            assertEquals("中文请求🙂", JSONObject(text).getJSONArray("messages").getJSONObject(0).getString("content"))
            val persisted = folder.walkTopDown().filter(File::isFile).map { it.readBytes().toString(Charsets.UTF_8) }.joinToString()
            assertFalse(persisted.contains("fixture-secret-879"))
            val metric = JSONObject().put("rawBytes", bytes.size).put("serializedBytes", wire.getInt("serializedBytes"))
            File("build/reports/s22-perf").apply { mkdirs() }.let { File(it, "item5-diagnostic-gateway.json").writeText(metric.toString(2)) }
            assertEquals(bytes.size, wire.getInt("serializedBytes"))
        } finally { folder.deleteRecursively() }
    }

    private fun rows(log: DiagnosticLog, trace: String): List<Pair<JSONObject, JSONObject>> =
        log.readTrace(trace).let { events -> (0 until events.length()).map { i ->
            val row = events.getJSONObject(i)
            row to JSONObject(log.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        } }

    @Test fun modelInvocationRecordsActualImagesAndToolCallsWithoutSecretsOrReasoning() {
        val folder = Files.createTempDirectory("diagnostic-model-").toFile()
        try {
            val log = DiagnosticLog(folder)
            val trace = log.span("model-evidence-1", "conversation", JSONObject().put("originMessageId", "origin-1"))
            val secret = "private-api-credential-879"
            val image = byteArrayOf(0x50, 0x4e, 0x47, 0x10, 0x33)
            val actual = object : TestChatGateway() {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "call-1", "write_result",
                        JSONObject().put("text", "PUBLIC_BODY_879").toString()))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                }
            }
            val request = ChatRequest(secret, "deepseek-flash", listOf(
                ChatMessage(Role.SYSTEM, "HOST_SCOPE_879"),
                ChatMessage(Role.USER, "User business text remains complete: $secret", images = listOf(
                    ChatImage("fixture.png", "image/png", Base64.getEncoder().encodeToString(image))))) ,
                listOf(ToolSpec("write_result", "Only /work/result is writable", "text", "result")),
                turnId = "turn-1", modelPlugin = "deepseek", diagnostic = trace)
            val output = mutableListOf<ChatStreamEvent>()
            DiagnosticChatGateway(actual).stream(request, output::add)
            val events = rows(log, trace.traceId)
            assertTrue(events.all { it.first.getString("traceId") == trace.traceId })
            val prepared = events.single { it.first.getString("eventType") == "model.request" }
            assertEquals(trace.spanId, prepared.first.getString("parentSpanId"))
            assertEquals("origin-1", prepared.first.getJSONObject("businessRefs").getString("originMessageId"))
            val picture = prepared.second.getJSONArray("messages").getJSONObject(1).getJSONArray("images").getJSONObject(0).getJSONObject("evidence")
            assertArrayEquals(image, log.readEvidence(picture))
            val terminal = events.single { it.first.getString("eventType") == "model.response" }
            assertEquals("ok", terminal.first.getString("outcome"))
            assertTrue(terminal.second.getBoolean("streamComplete"))
            assertTrue(terminal.second.toString().contains("call-1"))
            val persisted = folder.walkTopDown().filter(File::isFile).map { it.readBytes().toString(Charsets.UTF_8) }.joinToString()
            assertFalse(persisted.contains(secret))
            assertTrue(persisted.contains("PUBLIC_BODY_879"))
        } finally { folder.deleteRecursively() }
    }

    @Test fun interruptedModelPreservesPartialContentAndArgumentsWithOriginalCause() {
        val folder = Files.createTempDirectory("diagnostic-partial-").toFile()
        try {
            val log = DiagnosticLog(folder); val trace = log.span("partial-1", "conversation")
            val partial = "PUBLIC_PARTIAL_" + "x".repeat(180_000)
            val gateway = DiagnosticChatGateway(object : TestChatGateway() {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                    onEvent(ChatStreamEvent.Content(partial))
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "unfinished-call", "write_result", "{\"text\":"))
                    throw NetworkException("transport failed", java.io.IOException("socket closed at byte 187"))
                }
            })
            assertThrows(NetworkException::class.java) { gateway.stream(ChatRequest("", "fixture",
                listOf(ChatMessage(Role.USER, "Question")), emptyList(), diagnostic=trace)) {} }
            val events = rows(log, trace.traceId)
            val terminal = events.single { it.first.getString("eventType") == "model.response" }
            assertEquals("failed", terminal.first.getString("outcome"))
            assertEquals(partial, terminal.second.getString("content"))
            assertFalse(terminal.second.getBoolean("streamComplete"))
            assertTrue(terminal.second.toString().contains("unfinished-call"))
            assertTrue(events.single { it.first.getString("eventType") == "model.exception" }.second.toString().contains("socket closed at byte 187"))
        } finally { folder.deleteRecursively() }
    }

    @Test fun failedHttpKeepsFullPublicErrorBodyAndStatus() {
        val folder = Files.createTempDirectory("diagnostic-http-").toFile()
        val errorBody = JSONObject().put("error", JSONObject().put("message", "DETAIL_" + "x".repeat(50_000)).put("code", "bad_parameter")).toString()
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val served = FutureTask {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream().bufferedReader()
                        val headers = generateSequence { input.readLine() }.takeWhile(String::isNotEmpty).toList()
                        val size = headers.first { it.startsWith("Content-Length:",true) }.substringAfter(':').trim().toInt()
                        repeat(size) { input.read() }
                        val bytes = errorBody.toByteArray()
                        socket.getOutputStream().write(("HTTP/1.1 400 Bad Request\r\nContent-Length: ${bytes.size}\r\nx-request-id: observed-http-1\r\nConnection: close\r\n\r\n").toByteArray())
                        socket.getOutputStream().write(bytes)
                    }
                }
                Thread(served, "diagnostic-http-fixture").apply { isDaemon = true }.start()
                val log = DiagnosticLog(folder); val trace = log.span("http-1", "conversation")
                val gateway = DiagnosticChatGateway(CompletionsGateway(ModelHttp(baseUrl="http://127.0.0.1:${server.localPort}")))
                assertThrows(com.mindtravel.reduction.runtime.api.HttpStatusException::class.java) {
                    gateway.stream(ChatRequest("fixture-secret-1", "model", listOf(ChatMessage(Role.USER, "hello")), emptyList(), modelPlugin = "fixture", diagnostic=trace)) {}
                }
                served.get(10, TimeUnit.SECONDS)
                val events = rows(log,trace.traceId)
                val error = events.single { it.first.getString("eventType") == "model.http.error" }.second
                assertEquals(400, error.getInt("httpStatus"))
                assertEquals(errorBody, error.getJSONObject("body").toString())
                assertEquals("observed-http-1", events.single { it.first.getString("eventType") == "model.http.response" }.second.getString("requestId"))
            }
        } finally { folder.deleteRecursively() }
    }
}

private infix fun String.withStatus(code: Int) = com.mindtravel.reduction.runtime.api.model.ModelTransportResponse(code, body = this)
