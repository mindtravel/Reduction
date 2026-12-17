package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.model.RoutingChatGateway
import com.mindtravel.reduction.runtime.api.settings.ModelEndpoint
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.model.ToolLifetime
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext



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
        val gateway = RoutingChatGateway(mapOf("deepseek" to object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) { calls += request.modelPlugin }
        }))
        val request = ChatRequest("", "ignored", listOf(ChatMessage(Role.USER, "fixture")), emptyList(), modelPlugin = "deepseek")
        gateway.stream(request) {}
        for (selection in listOf("removed-provider", "", "unknown")) {
            org.junit.Assert.assertThrows(com.mindtravel.reduction.runtime.api.ApiException::class.java) {
                gateway.stream(request.copy(modelPlugin = selection)) {}
            }
        }
        assertEquals(listOf("deepseek"), calls)
    }

    @Test fun directApiUsesItsOwnTransport() {
        val request = ChatRequest("", "fixture",
            listOf(ChatMessage(Role.USER, "fixture")), emptyList())
        val plugin = object : ModelPlugin {
            override val id = "fixture"
            override val providers = setOf("deepseek")
            override fun gateway(provider: String, context: PluginContext): ChatGateway =
                CompletionsEndpointGateway(shared = object : TestChatGateway() {
                    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                        throw AssertionError("A direct API endpoint must not use the shared transport")
                    }
                })
        }
        val gateway = RoutingChatGateway.installed(listOf(plugin))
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
            Thread(directRequest, "fixture-deepseek-api").apply { isDaemon = true }.start()
            gateway.stream(request.copy(modelPlugin = "deepseek", model = "deepseek-flash",
                apiBase = "http://127.0.0.1:${server.localPort}/v1", apiKey = "fixture-key")) {}
            assertEquals(Triple("POST /v1/chat/completions HTTP/1.1", "Bearer fixture-key", "deepseek-flash"),
                directRequest.get(5, TimeUnit.SECONDS))
        }
    }

    @Test fun aCatalogueProviderWithASessionHeaderSendsItOnTheGenericEndpoint() {
        val plugin = object : ModelPlugin {
            override val id = "fixture"
            override val providers = setOf("deepseek")
            override val adapters = setOf("completions")
            override fun gateway(provider: String, context: PluginContext): ChatGateway = CompletionsEndpointGateway()
        }
        val gateway = RoutingChatGateway.installed(listOf(plugin))
        fun observe(selection: String, model: String, endpoint: ModelEndpoint = ModelEndpoint()): Map<String, String> =
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val served = FutureTask {
                    server.accept().use { client ->
                        client.soTimeout = 5_000
                        val reader = client.getInputStream().bufferedReader()
                        reader.readLine()
                        val headers = generateSequence { reader.readLine() }.takeWhile(String::isNotEmpty)
                            .associate { line -> line.substringBefore(':').lowercase() to line.substringAfter(':').trim() }
                        repeat(headers.getValue("content-length").toInt()) { reader.read() }
                        val reply = """data: {"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
                        client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: ${reply.length}\r\n" +
                            "Connection: close\r\n\r\n$reply").toByteArray())
                        headers
                    }
                }
                Thread(served, "fixture-generic-endpoint").apply { isDaemon = true }.start()
                gateway.stream(ChatRequest("fixture-key", model, listOf(ChatMessage(Role.USER, "fixture")), emptyList(),
                    modelPlugin = selection, apiBase = "http://127.0.0.1:${server.localPort}/v1", endpoint = endpoint)) {}
                served.get(5, TimeUnit.SECONDS)
            }
        val withHeader = ModelPlugins.providers.single { it.sessionHeader.isNotEmpty() }
        val withoutHeader = ModelPlugins.providers.first { it.sessionHeader.isEmpty() }
        val subscription = observe(withHeader.id, withHeader.defaultModel)
        assertEquals("Bearer fixture-key", subscription["authorization"])
        org.junit.Assert.assertTrue(subscription.getValue(withHeader.sessionHeader).matches(Regex("[0-9a-f-]{36}")))
        org.junit.Assert.assertFalse("A provider that asks for no session header gets none",
            observe(withoutHeader.id, withoutHeader.defaultModel).containsKey(withHeader.sessionHeader))
        // A custom entry declares for itself what a catalogue row would.
        val plain = observe("ws-custom", "fixture-model")
        assertEquals("Bearer fixture-key", plain["authorization"])
        org.junit.Assert.assertFalse(plain.containsKey(withHeader.sessionHeader))
        val custom = observe("ws-custom", "fixture-model",
            ModelEndpoint(headers = mapOf("X-Tenant" to "blue"), sessionHeader = "x-fixture-session"))
        assertEquals("Bearer fixture-key", custom["authorization"])
        assertEquals("blue", custom["x-tenant"])
        org.junit.Assert.assertTrue(custom.getValue("x-fixture-session").matches(Regex("[0-9a-f-]{36}")))
    }

    @Test fun changingASelectionWithinOneRunFailsBeforeAnotherTransportCall() {
        var requests = 0
        val gateway = RoutingChatGateway(mapOf("deepseek" to object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) { requests++ }
        }))
        ToolLifetime.Run().use { run ->
            val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "fixture")), emptyList(),
                modelPlugin = "deepseek", toolLifetime = run)
            gateway.stream(request) {}
            val failure = org.junit.Assert.assertThrows(ModelFailure::class.java) {
                gateway.stream(request.copy(model = "other-model")) {}
            }
            assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, failure.kind)
            assertEquals(1, requests)
        }
    }
}
