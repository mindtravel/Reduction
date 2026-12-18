package com.mindtravel.reduction.checks.application.model

import com.mindtravel.reduction.plugin.model.completions.CompletionsPlugin
import com.mindtravel.reduction.plugin.model.messages.MessagesPlugin
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.model.EndpointDetector
import com.mindtravel.reduction.runtime.model.EndpointTarget
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** Detection against local stand-ins for the kinds of address a user may fill in. */
class EndpointDetectionTest {
    // Messages first: the result must not depend on the order plugins were installed in.
    private val detector = EndpointDetector(listOf(MessagesPlugin(), CompletionsPlugin()))
    private val key = "fixture-secret-key"

    private class Site(val server: HttpServer, val seen: MutableList<String>) : AutoCloseable {
        val base get() = "http://127.0.0.1:${server.address.port}/v1"
        override fun close() = server.stop(0)
    }

    /** [answer] maps "METHOD path" and the request to a status and body. */
    private fun site(answer: (String, HttpExchange) -> Pair<Int, String>): Site {
        val seen = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            val call = exchange.requestMethod + " " + exchange.requestURI.path
            seen += call
            exchange.requestBody.readBytes()
            val (status, body) = answer(call, exchange)
            val bytes = body.toByteArray()
            if (status in 300..399) exchange.responseHeaders.add("Location", body)
            exchange.sendResponseHeaders(status, bytes.size.toLong().coerceAtLeast(1).takeIf { bytes.isNotEmpty() } ?: -1)
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return Site(server, seen)
    }

    private fun bearer(exchange: HttpExchange) = exchange.requestHeaders.getFirst("Authorization") == "Bearer $key"
    private fun keyHeader(exchange: HttpExchange) = exchange.requestHeaders.getFirst("x-api-key") == key
    private val completion = """{"id":"c","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"h"},"finish_reason":"length"}]}"""
    private val message = """{"id":"m","type":"message","role":"assistant","content":[{"type":"text","text":"h"}],"stop_reason":"max_tokens"}"""
    private val missing = 404 to """{"error":{"message":"not found"}}"""

    @Test fun anAddressThatOnlySpeaksChatCompletionsIsRecognisedAndSavedAsTheDefault() {
        site { call, exchange -> when {
            !bearer(exchange) -> 401 to "{}"
            call == "GET /v1/models" -> 200 to """{"object":"list","data":[{"id":"alpha","object":"model"}]}"""
            call == "POST /v1/chat/completions" -> 200 to completion
            else -> missing
        } }.use { site ->
            val found = detector.detect(EndpointTarget(site.base, key, "alpha"))
            assertEquals("completions", found.endpoint?.protocol)
            assertEquals("Chat Completions", found.label)
            // The default is not written, so the saved entry is what it always was.
            assertEquals(setOf("baseUrl", "model", "key"), ModelApi(site.base, "alpha", key, endpoint = found.endpoint!!).toJson().keySet())
        }
    }

    @Test fun anAddressThatOnlySpeaksMessagesIsRecognised() {
        site { call, exchange -> when {
            !keyHeader(exchange) || exchange.requestHeaders.getFirst("anthropic-version") == null -> 401 to "{}"
            call == "POST /v1/messages" -> 200 to message
            else -> missing
        } }.use { site ->
            val found = detector.detect(EndpointTarget(site.base, key, "beta"))
            assertEquals("messages", found.endpoint?.protocol)
            assertEquals("Messages", found.label)
            assertEquals("messages", ModelApi(site.base, "beta", key, endpoint = found.endpoint!!).toJson().getString("protocol"))
        }
    }

    @Test fun aModelListThatTagsEachModelDecidesForTheModelFilledIn() {
        val listing = """{"object":"list","data":[
            {"id":"alpha","api":{"chat-completions":{"base_url":"http://127.0.0.1:1/elsewhere"}}},
            {"id":"beta","api":{"messages":{"base_url":"http://127.0.0.1:1/elsewhere"}}},
            {"id":"gamma","api":{"responses":{}}},
            {"id":"delta","supported_endpoint_types":["anthropic"]}]}"""
        // Both interfaces answer every model, so only the list can tell them apart.
        fun aggregator() = site { call, _ -> when (call) {
            "GET /v1/models" -> 200 to listing
            "POST /v1/chat/completions" -> 200 to completion
            "POST /v1/messages" -> 200 to message
            else -> missing
        } }
        for ((model, protocol) in listOf("alpha" to "completions", "beta" to "messages", "delta" to "messages")) aggregator().use { site ->
            assertEquals(model, protocol, detector.detect(EndpointTarget(site.base, key, model)).endpoint?.protocol)
            val other = if (protocol == "messages") "POST /v1/chat/completions" else "POST /v1/messages"
            assertFalse(model, other in site.seen)
        }
        aggregator().use { site ->
            val found = detector.detect(EndpointTarget(site.base, key, "gamma"))
            assertNull(found.endpoint)
            assertTrue(found.message, "responses" in found.message)
            assertTrue("An interface nobody speaks costs no chat request", site.seen.none { it.startsWith("POST") })
        }
    }

    @Test fun anAddressNobodyUnderstandsKeepsTheDefaultAndSaysWhatToCheck() {
        site { _, _ -> missing }.use { site ->
            val found = detector.detect(EndpointTarget(site.base, key, "alpha"))
            assertNull(found.endpoint)
            assertTrue(found.message, "/v1" in found.message && "模型 ID" in found.message)
        }
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val unreachable = detector.detect(EndpointTarget("http://127.0.0.1:$closed/v1", key, "alpha"))
        assertNull(unreachable.endpoint)
        assertTrue(unreachable.message, "连接不上" in unreachable.message)
        assertNull(detector.detect(EndpointTarget("not an address", key, "alpha")).endpoint)
    }

    @Test fun probesStayOnTheFilledAddressAndNeverRepeatTheKey() {
        // A refusal that echoes the credential must not reach the user's screen.
        site { _, exchange ->
            val sent = exchange.requestHeaders.getFirst("Authorization") ?: exchange.requestHeaders.getFirst("x-api-key")
            401 to """{"error":{"message":"invalid key $sent"}}"""
        }.use { site ->
            val found = detector.detect(EndpointTarget(site.base, key, "alpha"))
            assertNull(found.endpoint)
            assertTrue(found.message, "密钥" in found.message)
            assertFalse(key in found.message)
            assertFalse(key in found.toString())
            assertFalse(key in EndpointTarget(site.base, key, "alpha").toString())
        }
        // A redirect to another host is an answer, not somewhere to send the key.
        site { _, _ -> 200 to completion }.use { elsewhere ->
            site { _, _ -> 307 to elsewhere.base + "/chat/completions" }.use { site ->
                val found = detector.detect(EndpointTarget(site.base, key, "alpha"))
                assertNull(found.endpoint)
                assertFalse(key in found.message)
                assertTrue(site.seen.isNotEmpty())
                assertEquals(emptyList<String>(), elsewhere.seen.toList())
            }
        }
    }
}
