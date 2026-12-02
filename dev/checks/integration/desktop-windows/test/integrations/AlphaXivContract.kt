package com.mindtravel.reduction.checks.desktopwindows.integrations

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.tool.search.research.AlphaXivResearch
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun verifyAlphaXivDiscovery() {
    val query = AlphaXivResearch.query(JSONObject().put("question","fixture research question")
        .put("keywords",JSONArray(listOf("method","benchmark","topic"))).put("difficulty",4))
    check(runCatching { AlphaXivResearch.query(JSONObject(query.toString()).put("difficulty",11)) }.isFailure)
    val methods = Collections.synchronizedList(mutableListOf<String>())
    val stall = AtomicBoolean()
    val streaming = CountDownLatch(1)
    val stopWriting = CountDownLatch(1)
    val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
    val workers = Executors.newFixedThreadPool(2)
    server.executor = workers
    server.createContext("/mcp") { call ->
        call.use {
            check(call.requestHeaders.getFirst("Authorization")=="Bearer fixture")
            if(call.requestMethod=="DELETE"){
                check(call.requestHeaders.getFirst("Mcp-Session-Id")=="fixture-session")
                methods.add("DELETE");call.sendResponseHeaders(204,-1);return@createContext
            }
            val packet=JSONObject(call.requestBody.bufferedReader().readText())
            val method=packet.getString("method");methods.add(method)
            val reply=when(method){
                "initialize" -> {
                    call.responseHeaders.add("Mcp-Session-Id","fixture-session")
                    call.responseHeaders.add("Content-Type","application/json")
                    """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}}"""
                }
                "notifications/initialized" -> {
                    check(!packet.has("id"))
                    call.sendResponseHeaders(202,-1);return@createContext
                }
                "tools/call" -> {
                    check(call.requestHeaders.getFirst("Mcp-Session-Id")=="fixture-session")
                    check(call.requestHeaders.getFirst("MCP-Protocol-Version")=="2025-06-18")
                    val params=packet.getJSONObject("params")
                    check(params.getString("name")=="discover_papers")
                    check(params.getJSONObject("arguments").similar(query))
                    call.responseHeaders.add("Content-Type","text/event-stream")
                    if (stall.get()) {
                        call.sendResponseHeaders(200, 0)
                        call.responseBody.write("data: ".toByteArray())
                        call.responseBody.flush()
                        streaming.countDown()
                        stopWriting.await(10, TimeUnit.SECONDS)
                        return@createContext
                    }
                    "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"candidate paper\"}]}}\n\n"
                }
                else -> error(method)
            }.toByteArray()
            call.sendResponseHeaders(200,reply.size.toLong());call.responseBody.write(reply)
        }
    }
    server.start()
    try {
        val url = "http://127.0.0.1:${server.address.port}/mcp"
        val expected = listOf("initialize","notifications/initialized","tools/call","DELETE")
        check(AlphaXivResearch.exchange(query,"fixture",url)=="candidate paper")
        check(methods==expected)
        methods.clear()
        stall.set(true)
        val cancellation = CancelSignal()
        val pending = FutureTask { runCatching { AlphaXivResearch.exchange(query, "fixture", url, cancellation) } }
        Thread(pending).apply { isDaemon = true; start() }
        check(streaming.await(5, TimeUnit.SECONDS))
        cancellation.cancel()
        check(pending.get(5, TimeUnit.SECONDS).isFailure)
        check(methods==expected)
        println("PASS alphaXiv cancelled a held stream and closed the remote session")
    } finally {
        stopWriting.countDown()
        server.stop(0)
        workers.shutdownNow()
    }
}
