package com.mindtravel.reduction.checks.application.harness.node

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.NodeReview
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.WorkspaceNodeAttempt
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.chat.model.openModelSession
import com.mindtravel.reduction.runtime.chat.model.streamBound

import com.mindtravel.reduction.plugin.model.routing.DeepSeekChatGateway

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** MS04: material pages and the final answer borrow one actual provider session. */
class WorkspaceModelLifetimeTest {
    private fun frame(delta: JSONObject, finish: String? = null) = "data: " + JSONObject().put("choices", JSONArray()
        .put(JSONObject().put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL))) + "\n\n"
    private fun call(id: String, state: String) = frame(JSONObject().put("reasoning_content", state)) +
        frame(JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("index", 0).put("id", id)
            .put("function", JSONObject().put("name", "lookup").put("arguments", "{\"topic\":\"sample\",\"summary\":\"Read sample\"}")))), "tool_calls") + "data: [DONE]\n\n"
    private fun answer(text: String) = frame(JSONObject().put("content", text), "stop") + "data: [DONE]\n\n"

    @Test fun attemptRetainsBothPagesReasoningAndReceiptsThroughTheSingleFinalReply() {
        val wire = CopyOnWriteArrayList<JSONObject>()
        val failure = AtomicReference<Throwable?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            try {
            assertEquals("POST", exchange.requestMethod)
            val body = JSONObject(exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }); wire += body
            assertEquals("enabled", body.getJSONObject("thinking").getString("type"))
            val result = when (wire.size) {
                in 1..30 -> call("page-one-${wire.size}", "PAGE_ONE_STATE_${wire.size}")
                31 -> {
                    val messages = body.getJSONArray("messages")
                    val assistants = (0 until messages.length()).map(messages::getJSONObject).filter { it.optString("role") == "assistant" }
                    assertEquals((1..30).map { "PAGE_ONE_STATE_$it" }, assistants.map { it.getString("reasoning_content") })
                    assertEquals("page-one-30", messages.getJSONObject(messages.length() - 1).getString("tool_call_id"))
                    answer("{\"_read\":\"file/0\",\"offset\":1200}")
                }
                32 -> call("page-two-call", "PAGE_TWO_STATE")
                33 -> {
                    assertTrue(body.has("tools"))
                    val messages = body.getJSONArray("messages")
                    val rows = (0 until messages.length()).map(messages::getJSONObject)
                    val assistants = rows.filter { it.optString("role") == "assistant" }
                    assertEquals((1..30).map { "PAGE_ONE_STATE_$it" } + "PAGE_TWO_STATE", assistants.map { it.getString("reasoning_content") })
                    assertEquals((1..30).map { "page-one-$it" } + "page-two-call", rows.filter { it.optString("role") == "tool" }.map { it.getString("tool_call_id") })
                    assertEquals((1..31).map { "receipt-$it" }, rows.filter { it.optString("role") == "tool" }.map { it.getString("content") })
                    answer("Both observed receipts verified")
                }
                else -> error("Unexpected additional model round")
            }
            val bytes = result.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                runCatching { exchange.sendResponseHeaders(500, -1) }
            } finally { exchange.close() }
        }
        server.start()
        try {
        val address = "http://127.0.0.1:${server.address.port}/v1"
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
            assertEquals("127.0.0.1", chain.request().url.host)
            chain.proceed(chain.request())
        }.build()
        val actual = DeepSeekChatGateway(DeepSeekHttp(client, address))
        var opened = 0
        var closed = 0
        val gateway = object : ModelSessionGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
            override fun openModelSession(request: ChatRequest): ModelSession {
                opened++
                val session = actual.openModelSession(request)
                return object : ModelSession by session { override fun close() { closed++; session.close() } }
            }
        }
        var executions = 0
        val tools = ToolRegistry(listOf(object : ChatTool {
            override val spec = ToolSpec("lookup", "Read fixture", "topic", "Fixture topic")
            override fun execute(argumentsJson: String): String { assertEquals("sample", JSONObject(argumentsJson).getString("topic")); return "receipt-${++executions}" }
        }))
        val attempt = WorkspaceNodeAttempt()
        val base = ChatRequest("fixture", "fixture-model", listOf(ChatMessage(Role.USER, "first material page")), emptyList(),
            modelPlugin = "deepseek", apiBase = address,
            pluginOptions = ModelPluginOptions("deepseek", JSONObject("{\"thinking\":{\"type\":\"enabled\"}}")))
        fun model(request: ChatRequest) = buildList { gateway.stream(request) { add(it) } }
        attempt.use {
            val first = attempt.runPage(base, tools, true, {}, { NodeReview() }, ::model)
            assertEquals("reading", first.stopReason)
            assertEquals(1200, first.pageRequest!!.getInt("offset"))
            assertEquals(30, executions)
            assertEquals(0, closed)
            val second = attempt.runPage(base.copy(messages = listOf(ChatMessage(Role.USER, "second material page"))), tools, false, {}, { NodeReview() }, ::model)
            assertEquals("returned", second.stopReason)
            assertEquals("Both observed receipts verified", second.text)
            assertEquals(0, closed)
        }
        assertEquals(1, opened); assertEquals(1, closed)
        assertEquals(31, executions); assertEquals(33, wire.size)
        attempt.close(); assertEquals(1, closed)
        val rejected = assertThrows(ModelFailure::class.java) {
            attempt.runPage(base, tools, false, {}, { NodeReview() }, ::model)
        }
        assertEquals(ModelFailureKind.CLOSED, rejected.kind)
        assertEquals(33, wire.size)
        failure.get()?.let { throw AssertionError("Loopback provider assertion failed", it) }
        } catch (error: Throwable) {
            failure.get()?.takeIf { it !== error }?.let(error::addSuppressed)
            throw error
        } finally { server.stop(0) }
    }
}
