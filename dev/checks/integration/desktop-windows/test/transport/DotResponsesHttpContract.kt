package com.mindtravel.reduction.checks.desktopwindows.transport

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.app.desktophost.transport.DotResponsesHttp
import com.mindtravel.reduction.app.desktophost.pairing.PhoneDotStreams

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.plugin.model.routing.RoutingChatGateway
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CancellationException

internal fun verifyDotResponsesReconnect() {
    verifyTypedModelTransport()
    verifyDotDiagnosticPartialStream()
    verifyPhoneDotStreamResume()
    verifyPhoneCancellationDiagnosticBoundary()
    val bind = InetAddress.getByName("127.0.0.1")
    val port = ServerSocket(0, 1, bind).use { it.localPort }
    val endpoint = "http://127.0.0.1:$port/v1/responses"
    val http = DotResponsesHttp()
    val otherGateway = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("Unexpected model route")
    }
    val gateway = RoutingChatGateway.builtIn(otherGateway) { body, signal, diagnostic -> http.post(endpoint, body, signal, diagnostic=diagnostic) }
    val session = ChatSession(gateway, pause = {})
    val request = ChatRequest("", "gpt-6.2-astra-dot", listOf(ChatMessage(Role.USER, "已保存的回答")), emptyList(),
        modelPlugin = "dot-astra")
    val tools = ToolRegistry(emptyList())

    val offline = DotReplyTrace()
    val failure = runCatching { session.run(request, tools, offline) }.exceptionOrNull()
    check(failure is NetworkException && failure.message == "无法连接 Dot 服务")
    check(offline.retries == (2..ChatSession.ATTEMPTS).toList() && offline.reply == null)

    var server: HttpServer? = null
    val recovered = DotReplyTrace {
        check(server == null)
        server = HttpServer.create(InetSocketAddress(bind, port), 0).apply {
            createContext("/v1/responses") { exchange ->
                exchange.use {
                    exchange.requestBody.readBytes()
                    val reply = "data: " +
                        """{"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"已收到回答"}]}]}}""" +
                        "\n\n"
                    val body = reply.toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
            }
            start()
        }
    }
    try {
        session.run(request, tools, recovered)
        check(recovered.retries == listOf(2) && recovered.reply == "已收到回答")
    } finally {
        server?.stop(0)
    }

    val cancelled = DotReplyTrace()
    val signal = CancelSignal().apply { cancel() }
    check(runCatching { session.run(request.copy(cancellation = signal), tools, cancelled) }.exceptionOrNull() is CancellationException)
    check(cancelled.retries.isEmpty() && cancelled.reply == null)
}

private fun verifyDotDiagnosticPartialStream() {
    val directory = java.nio.file.Files.createTempDirectory("dot-wire-diagnostics-").toFile()
    val log = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(directory)
    val context = log.span("dot-partial", "conversation")
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val frame = "data: {\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"partial-call-1\",\"delta\":\"PUBLIC_ARGUMENT_FRAGMENT\"}\n\n"
    server.createContext("/v1/responses") { exchange -> exchange.use {
        it.requestBody.readBytes()
        it.sendResponseHeaders(200, 0)
        it.responseBody.write(frame.toByteArray())
        it.responseBody.flush()
        // EOF without a terminal event is incomplete even though HTTP ended normally.
    } }
    server.start()
    try {
        val gateway = com.mindtravel.reduction.plugin.model.routing.DiagnosticChatGateway(RoutingChatGateway.builtIn(object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("wrong route")
        }, streamDot = { bytes, signal, diagnostic, delta -> DotResponsesHttp().post(
            "http://127.0.0.1:${server.address.port}/v1/responses", bytes, signal, onDelta=delta, diagnostic=diagnostic) },
            sendToDot = { _, _, _ -> error("unexpected buffered request") }))
        val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "partial stream")), emptyList(),
            modelPlugin="dot-astra", diagnostic=context)
        val interrupted = runCatching { gateway.stream(request) {} }.exceptionOrNull()
        check(interrupted is com.mindtravel.reduction.runtime.api.model.ModelFailure &&
            interrupted.kind == com.mindtravel.reduction.runtime.api.model.ModelFailureKind.INCOMPLETE)
        val events = log.readTrace(context.traceId)
        val payloads = (0 until events.length()).map { i ->
            events.getJSONObject(i) to org.json.JSONObject(log.readEvidence(events.getJSONObject(i).getJSONObject("dataRef")).toString(Charsets.UTF_8))
        }
        check(payloads.single { it.first.getString("eventType") == "model.wire.response_batch" }.second.toString().contains("PUBLIC_ARGUMENT_FRAGMENT"))
        val result = payloads.single { it.first.getString("eventType") == "model.response" }
        check(result.first.getString("outcome") == "failed" && !result.second.getBoolean("streamComplete"))
        println("PASS Dot transport retains partial wire tool arguments before terminal validation failure")
    } finally { server.stop(0); directory.deleteRecursively() }
}

private fun verifyPhoneDotStreamResume() {
    val slot = java.util.concurrent.Semaphore(1)
    val streams = PhoneDotStreams(slot)
    val owner = java.util.UUID.randomUUID()
    val id = java.util.UUID.randomUUID()
    val continueReply = java.util.concurrent.CountDownLatch(1)
    val cancelled = java.util.concurrent.CountDownLatch(1)
    streams.start(owner, id, "same request") { signal, delta, _ ->
        signal.onCancel { cancelled.countDown() }.use {
            delta("first ")
            check(continueReply.await(5, java.util.concurrent.TimeUnit.SECONDS))
            delta("second")
            "terminal"
        }
    }
    try {
        streams.start(owner, id, "same request") { _, _, _ -> error("duplicate upstream request") }
        check(runCatching { streams.start(owner, id, "different") { _, _, _ -> "" } }.isFailure)
        check(runCatching { streams.read(java.util.UUID.randomUUID(), id, 0) }.isFailure)
        repeat(2) { check(streams.read(owner, id, 0).getString("delta") == "first ") }
        continueReply.countDown()
        var frame = streams.read(owner, id, 6)
        check(frame.getString("delta") == "second")
        if (!frame.has("result")) frame = streams.read(owner, id, 12)
        check(frame.getString("result") == "terminal")
        streams.cancel(owner, id)
        check(runCatching { streams.read(owner, id, 0) }.isFailure)
        check(runCatching { streams.start(owner, id, "same request") { _, _, _ -> error("closed ID replayed") } }.isFailure)
        val next = java.util.UUID.randomUUID()
        val started = java.util.concurrent.CountDownLatch(1)
        streams.start(owner, next, "ongoing") { signal, _, _ ->
            started.countDown()
            signal.onCancel { cancelled.countDown() }.use { check(cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            signal.ensureActive()
            error("Expected cancellation")
        }
        check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        streams.cancelAll()
        check(cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS))
        check(runCatching { streams.read(owner, next, 0) }.isFailure)
    } finally {
        continueReply.countDown()
        streams.cancelAll()
    }
}

private fun verifyPhoneCancellationDiagnosticBoundary() {
    val folder = java.nio.file.Files.createTempDirectory("phone-cancel-diagnostics").toFile()
    val log = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(folder)
    val streams = PhoneDotStreams(java.util.concurrent.Semaphore(1))
    val owner = java.util.UUID.randomUUID()
    val id = java.util.UUID.randomUUID()
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    val finished = java.util.concurrent.CountDownLatch(1)
    fun events(): List<org.json.JSONObject> = log.readTrace("phone-cancel").let { rows ->
        (0 until rows.length()).map(rows::getJSONObject)
    }
    streams.start(owner,id,"fixture",diagnostic = { log.span("phone-cancel","phone.stream") }) { signal, _, _ ->
        entered.countDown()
        check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))
        try { signal.ensureActive(); "unexpected" } finally { finished.countDown() }
    }
    try {
        check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS))
        streams.cancel(owner,id)
        check(events().count { it.getString("eventType")=="cancellation.requested" } == 1)
        check(events().none { it.getString("eventType") in setOf("cancellation.observed","phone.stream.finished") })
        check(runCatching { streams.start(owner,id,"fixture") { _,_,_ -> error("Replayed cancelled request") } }.isFailure)
        release.countDown()
        check(finished.await(5,java.util.concurrent.TimeUnit.SECONDS))
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (events().none { it.getString("eventType")=="cancellation.observed" } && System.nanoTime() < deadline) Thread.sleep(10)
        val rows = events()
        check(rows.single { it.getString("eventType")=="phone.stream.finished" }.getString("outcome")=="cancelled")
        check(rows.count { it.getString("eventType")=="cancellation.observed" } == 1)
        println("PASS phone cancellation records request before actual worker completion and prevents closed-ID replay")
    } finally { release.countDown(); streams.cancelAll(); log.close(); folder.deleteRecursively() }
}

private class DotReplyTrace(private val retry: () -> Unit = {}) : ChatCallbacks {
    val retries = mutableListOf<Int>()
    var reply: String? = null
        private set

    override fun onRetrying(attempt: Int, attempts: Int) {
        retries.add(attempt)
        retry()
    }

    override fun onToken(text: String) = Unit
    override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) = error("Unexpected tool call")
    override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) = error("Unexpected tool result")
    override fun onCompleted(text: String) { reply = text }
    override fun onFailed(message: String) = error(message)
}
