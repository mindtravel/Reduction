package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.model.chat.ChatGateway
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ChatRequest
import com.mindtravel.reduction.model.chat.ChatStreamEvent
import com.mindtravel.reduction.model.chat.ModelStreamingTransport
import com.mindtravel.reduction.model.chat.ModelTransport
import com.mindtravel.reduction.model.chat.Role
import com.mindtravel.reduction.model.chat.RoutingChatGateway
import com.sun.net.httpserver.HttpServer
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object ModelTransportContract {
    @JvmStatic fun main(args: Array<String>) {
        verifyDotResponsesReconnect()
        val folder = java.nio.file.Files.createTempDirectory("typed-transport-contract-").toFile()
        try { verifyPhoneControlGrant(folder) } finally { folder.deleteRecursively() }
        println("PASS typed model transport and existing Dot/phone contracts")
    }
}

internal fun verifyTypedModelTransport() {
    val traces = JSONArray()
    fun trace(vararg edges: Pair<String,String>) { traces.put(JSONArray(edges.map { (event,state) -> JSONObject().put("event",event).put("state",state) })) }
    val requests = AtomicInteger()
    val released = AtomicInteger()
    val streaming = CountDownLatch(1)
    val unblock = CountDownLatch(1)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
    val body = "plain body\nDOT_HTTP=503\n原文保持"
    server.createContext("/") { exchange ->
        requests.incrementAndGet()
        exchange.requestBody.readBytes()
        when(exchange.requestURI.path) {
            "/stream" -> exchange.use {
                it.sendResponseHeaders(200,0);it.responseBody.write("data: {\"type\":\"response.output_text.delta\",\"delta\":\"first\"}\n\n".toByteArray());it.responseBody.flush()
                streaming.countDown();unblock.await(5,TimeUnit.SECONDS)
            }
            "/broken" -> runCatching { exchange.use {
                it.sendResponseHeaders(200,100);it.responseBody.write("short".toByteArray());it.responseBody.flush()
            } }
            else -> exchange.use {
                val status=if(it.requestURI.path=="/denied")503 else 202
                it.responseHeaders.add("X-Observed","first");it.responseHeaders.add("X-Observed","second")
                it.responseHeaders.add("Content-Type","text/plain; charset=utf-8")
                val bytes=body.toByteArray();it.sendResponseHeaders(status,bytes.size.toLong());it.responseBody.write(bytes)
            }
        }
    }
    server.start()
    val client=OkHttpClient.Builder().eventListener(object:EventListener(){
        override fun connectionReleased(call:Call,connection:Connection){released.incrementAndGet()}
    }).build()
    val http=DotResponsesHttp(client)
    val endpoint="http://127.0.0.1:${server.address.port}"
    try {
        val chunks=StringBuilder()
        val before=released.get()
        val success=http.post(endpoint+"/ok",byteArrayOf(),CancelSignal(),onDelta=chunks::append)
        check(success.statusCode==202 && success.body==body && chunks.toString()==body)
        check(success.headerValues("x-observed").toSet()==setOf("first","second"))
        check(released.get()>before) { "Response connection was not released before returning" }
        trace("MT01" to "Reading","MT03" to "Returned")
        val denied=http.post(endpoint+"/denied",byteArrayOf(),CancelSignal(),onDelta={error("HTTP failure emitted successful body fragments")})
        check(denied.statusCode==503 && denied.body==body)
        trace("MT01" to "Reading","MT04" to "Returned")
        val beforeCancel=requests.get()
        check(runCatching{http.post(endpoint,byteArrayOf(),CancelSignal().apply{cancel()})}.exceptionOrNull() is CancellationException)
        check(requests.get()==beforeCancel)
        trace("MT02" to "Cancelled")
        val beforeBroken=released.get()
        check(runCatching{http.post(endpoint+"/broken",byteArrayOf(),CancelSignal())}.exceptionOrNull() is NetworkException)
        check(released.get()>beforeBroken)
        trace("MT01" to "Reading","MT05" to "Failed")
        val signal=CancelSignal();val result=AtomicReference<Throwable?>();val ended=CountDownLatch(1)
        val beforeStream=released.get()
        val worker=Thread{try{http.post(endpoint+"/stream",byteArrayOf(),signal)}catch(error:Throwable){result.set(error)}finally{ended.countDown()}}
        worker.start();check(streaming.await(5,TimeUnit.SECONDS));signal.cancel();check(ended.await(5,TimeUnit.SECONDS));worker.join()
        check(result.get() is CancellationException && released.get()>beforeStream)
        trace("MT01" to "Reading","MT06" to "Cancelled")
    } finally { unblock.countDown();server.stop(0);client.connectionPool.evictAll();client.dispatcher.executorService.shutdownNow() }

    var launched = false
    val missingExecutable = DotResponsesShell({ emptyList() }, { launched = true; throw java.io.IOException("fixture missing executable") })
    check(runCatching { missingExecutable.post(byteArrayOf(), CancelSignal().apply { cancel() }, 5) }.exceptionOrNull() is CancellationException)
    check(!launched)
    trace("MT02" to "Cancelled")
    check(runCatching { missingExecutable.post(byteArrayOf(), CancelSignal(), 5) }.exceptionOrNull() is NetworkException)
    check(launched)
    trace("MT01" to "Reading", "MT05" to "Failed")
    val process=AtomicReference<Process>()
    fun shell(script:String)=DotResponsesShell({listOf("python3","-u","-c",script)},{args->ProcessBuilder(args).start().also(process::set)})
    val script="import sys;sys.stdin.buffer.read();sys.stdout.write('HTTP/1.1 100 Continue\\r\\n\\r\\nHTTP/1.1 202 Accepted\\r\\nX-Observed: one\\r\\nX-Observed: two\\r\\n\\r\\nbody\\nDOT_HTTP=599\\n');sys.stdout.flush()"
    val raw=shell(script).post(byteArrayOf(),CancelSignal(),5)
    check(raw.statusCode==202 && raw.headerValues("x-observed")==listOf("one","two") && raw.body=="body\nDOT_HTTP=599\n")
    check(!process.get().isAlive)
    trace("MT01" to "Reading","MT03" to "Returned")
    check(runCatching{shell("import sys;sys.stdin.buffer.read();sys.stdout.write('HTTP/1.1 200 OK\\r\\n\\r\\nbody');sys.exit(7)").post(byteArrayOf(),CancelSignal(),5)}.exceptionOrNull() is NetworkException)
    check(!process.get().isAlive)
    trace("MT01" to "Reading","MT05" to "Failed")
    val signalled=CountDownLatch(1);val signal=CancelSignal();val error=AtomicReference<Throwable?>()
    val waiting=shell("import sys,time;sys.stdin.buffer.read();sys.stdout.write('HTTP/1.1 200 OK\\r\\n\\r\\npartial');sys.stdout.flush();time.sleep(30)")
    val worker=Thread{try{waiting.post(byteArrayOf(),signal,5,onDelta={signalled.countDown()})}catch(failure:Throwable){error.set(failure)}}
    worker.start();check(signalled.await(5,TimeUnit.SECONDS));signal.cancel();worker.join(5_000)
    check(!worker.isAlive && error.get() is CancellationException && !process.get().isAlive)
    trace("MT01" to "Reading","MT06" to "Cancelled")
    val visibleWhileReading = verifyModelContentTiming(streaming = true)
    val bufferedUntilComplete = verifyModelContentTiming(streaming = false)
    val output=File(System.getenv("REDUCTION_MODEL_TRANSPORT_EVIDENCE") ?: "build/reports/model-transport").apply{mkdirs()}
    File(output,"observed.json").writeText(JSONObject().put("status","passed").put("traces",traces)
        .put("httpRequests",requests.get()).put("releasedConnections",released.get()).put("shellProcessExited",true).put("firstModelContentBeforeEnd",visibleWhileReading)
        .put("bufferedContentWaitsForEnd",bufferedUntilComplete).toString(2))
    println("PASS typed HTTP/shell statuses, repeated headers, literal body, early cancellation, broken stream, and observed resource closure")
}


/** Hold the HTTP tail until the observer has checked whether actual model content is visible. */
private fun verifyModelContentTiming(streaming: Boolean): Boolean {
    val text = "visible while HTTP is open"
    val prefixWritten = CountDownLatch(1)
    val releaseTail = CountDownLatch(1)
    val contentSeen = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val tailWritten = java.util.concurrent.atomic.AtomicBoolean()
    val released = AtomicInteger()
    val error = AtomicReference<Throwable?>()
    val events = java.util.concurrent.CopyOnWriteArrayList<ChatStreamEvent>()
    val signal = CancelSignal()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange -> exchange.use {
        val request = JSONObject(it.requestBody.bufferedReader().readText())
        if (request.has("dots_release_tool_lease")) {
            val bytes = "{}".toByteArray()
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.write(bytes)
        } else {
            it.responseHeaders.add("Content-Type", "text/event-stream")
            it.sendResponseHeaders(200, 0)
            val prefix = JSONObject().put("type", "response.output_text.delta").put("delta", text)
            it.responseBody.write(("data: " + prefix + "\n\n").toByteArray())
            it.responseBody.flush()
            prefixWritten.countDown()
            check(releaseTail.await(5, TimeUnit.SECONDS))
            val output = JSONArray().put(JSONObject().put("type", "message").put("role", "assistant")
                .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text))))
            val terminal = JSONObject().put("type", "response.completed")
                .put("response", JSONObject().put("id", "timing-fixture").put("status", "completed").put("output", output))
            tailWritten.set(true)
            it.responseBody.write(("data: " + terminal + "\n\n").toByteArray())
        }
    } }
    server.start()
    val client = OkHttpClient.Builder().eventListener(object : EventListener() {
        override fun connectionReleased(call: Call, connection: Connection) { released.incrementAndGet() }
    }).build()
    val http = DotResponsesHttp(client)
    val endpoint = "http://127.0.0.1:" + server.address.port
    val buffered: ModelTransport = { bytes, cancellation, diagnostic ->
        http.post(endpoint, bytes, cancellation, diagnostic = diagnostic)
    }
    val raw: ModelStreamingTransport = { bytes, cancellation, diagnostic, fragment ->
        http.post(endpoint, bytes, cancellation, onDelta = fragment, diagnostic = diagnostic)
    }
    val gateway = RoutingChatGateway.builtIn(object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("wrong model route")
    }, streamDot = if (streaming) raw else null, sendToDot = buffered)
    val worker = Thread {
        try {
            gateway.stream(ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "timing fixture")), emptyList(),
                modelPlugin = "dot-astra", cancellation = signal)) { event ->
                events.add(event)
                if (event is ChatStreamEvent.Content) contentSeen.countDown()
            }
        } catch (failure: Throwable) { error.set(failure) }
        finally { finished.countDown() }
    }.apply { isDaemon = true }
    try {
        worker.start()
        check(prefixWritten.await(5, TimeUnit.SECONDS))
        if (streaming) {
            check(contentSeen.await(5, TimeUnit.SECONDS)) { "Model content was buffered until response end" }
            check(!tailWritten.get() && finished.count == 1L)
        } else {
            check(contentSeen.count == 1L && finished.count == 1L)
        }
        releaseTail.countDown()
        check(finished.await(5, TimeUnit.SECONDS))
        worker.join()
        check(error.get() == null) { "Model timing fixture failed: " + error.get() }
        check(events.filterIsInstance<ChatStreamEvent.Content>() == listOf(ChatStreamEvent.Content(text)))
        check(released.get() >= 1)
        println("PASS actual HTTP/model timing streaming=$streaming with observed response closure")
        return true
    } finally {
        signal.cancel()
        releaseTail.countDown()
        worker.join(5_000)
        server.stop(0)
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }
}
