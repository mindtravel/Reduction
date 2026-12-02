package com.mindtravel.reduction.plugin.model.routing

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime



import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class RoutingChatGatewayTest {
    @Test fun onlyTheSelectedInstalledAdapterMayReceiveTheRequest() {
        val calls = mutableListOf<String>()
        val gateway = RoutingChatGateway(mapOf("gpt-dot" to object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) { calls += request.modelPlugin }
        }))
        val request = ChatRequest("", "ignored", listOf(ChatMessage(Role.USER, "fixture")), emptyList(), modelPlugin = "dot-sol")
        gateway.stream(request) {}
        for (selection in listOf("codex-sol", "", "unknown")) {
            org.junit.Assert.assertThrows(com.mindtravel.reduction.runtime.api.ApiException::class.java) {
                gateway.stream(request.copy(modelPlugin = selection)) {}
            }
        }
        assertEquals(listOf("dot-sol"), calls)
    }
    @Test fun codexAndItsDotExtensionUseIndependentTransportsAndToolLifetimes() {
        val plain = mutableListOf<JSONObject>()
        val extended = mutableListOf<JSONObject>()
        val done = """data: {"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}}""" + "\n" withStatus 200
        val gateway = RoutingChatGateway.builtIn(object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("unexpected fallback")
        }, sendToCodex = { bytes, _, _ -> plain += JSONObject(String(bytes, Charsets.UTF_8)); done },
           sendToDot = { bytes, _, _ -> extended += JSONObject(String(bytes, Charsets.UTF_8)); done })
        val base = ChatRequest("", "ignored", listOf(ChatMessage(Role.USER, "hello")),
            listOf(ToolSpec("lookup", "lookup", "name", "name")))
        val text = mutableListOf<String>()
        for (profile in listOf("codex-astra", "dot-astra", "codex-sol", "dot-sol", "codex-6-1-terra", "dot-6-astra")) {
            ToolLifetime.Run().use { run ->
                gateway.stream(base.copy(modelPlugin = profile, toolLifetime = run)) { event ->
                    if (event is ChatStreamEvent.Content) text += event.text
                }
            }
        }
        assertEquals(List(6) { "ok" }, text)
        assertEquals(listOf("gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-terra"), plain.map { it.getString("model") })
        assertEquals(listOf("gpt-6.2-astra-dot", "gpt-6.2-sol-dot", "gpt-6-astra-dot"), extended.map { it.getString("model") })
        assertEquals(true, plain.none { it.has("metadata") })
        assertEquals(3, extended.map { it.getJSONObject("metadata").getString("dots_tool_lease") }.distinct().size)
        assertEquals(plain.first().getJSONArray("tools").toString(), extended.first().getJSONArray("tools").toString())
    }

    @Test fun dotModelsAndDirectApiUseTheirOwnTransports() {
        val request = ChatRequest("", "gpt-6.2-astra-dot",
            listOf(ChatMessage(Role.USER, "fixture")), emptyList())
        val dotModels = mutableListOf<String>()
        val gateway = RoutingChatGateway.builtIn(object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                error("Unexpected default route")
            }
        }) { payload, _, _ ->
            dotModels += JSONObject(payload.toString(Charsets.UTF_8)).getString("model")
            """data: {"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}}""" + "\n" withStatus 200
        }
        gateway.stream(request.copy(modelPlugin = "dot-astra")) {}
        gateway.stream(request.copy(modelPlugin = "dot-sol", model = "gpt-6.2-sol-dot")) {}

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val directRequest = FutureTask {
                server.accept().use { client ->
                    client.soTimeout = 5_000
                    val reader = client.getInputStream().bufferedReader()
                    val requestLine = reader.readLine()
                    val headers = generateSequence { reader.readLine() }.takeWhile(String::isNotEmpty)
                        .associate { line -> line.substringBefore(':').lowercase() to line.substringAfter(':').trim() }
                    val body = CharArray(headers.getValue("content-length").toInt()) { reader.read().toChar() }
                    val reply = """data: {"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
                    client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: ${reply.length}\r\n" +
                        "Connection: close\r\n\r\n$reply").toByteArray())
                    Triple(requestLine, headers["authorization"], JSONObject(String(body)).getString("model"))
                }
            }
            Thread(directRequest, "fixture-gpt-api").apply { isDaemon = true }.start()
            gateway.stream(request.copy(modelPlugin = "chatgpt", model = "gpt-6.2-astra-dot",
                apiBase = "http://127.0.0.1:${server.localPort}/v1", apiKey = "fixture-key")) {}
            assertEquals(Triple("POST /v1/chat/completions HTTP/1.1", "Bearer fixture-key", "gpt-6.2-astra-dot"),
                directRequest.get(5, TimeUnit.SECONDS))
        }
        assertEquals(listOf("gpt-6.2-astra-dot", "gpt-6.2-sol-dot"), dotModels)
    }

    @Test fun changingASelectionWithinOneRunFailsBeforeAnotherTransportCall() {
        var requests = 0
        val done = """data: {"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}}""" + "\n" withStatus 200
        val gateway = RoutingChatGateway.builtIn(object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("unexpected fallback")
        }, sendToCodex = { _, _, _ -> requests++; done }, sendToDot = { _, _, _ -> requests++; done })
        ToolLifetime.Run().use { run ->
            val request = ChatRequest("", "ignored", listOf(ChatMessage(Role.USER, "fixture")), emptyList(),
                modelPlugin = "codex-astra", toolLifetime = run)
            gateway.stream(request) {}
            val failure = org.junit.Assert.assertThrows(ModelFailure::class.java) {
                gateway.stream(request.copy(modelPlugin = "dot-astra")) {}
            }
            assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, failure.kind)
            assertEquals(1, requests)
        }
    }
}

private infix fun String.withStatus(code: Int) = com.mindtravel.reduction.runtime.api.model.ModelTransportResponse(code, body = this)
