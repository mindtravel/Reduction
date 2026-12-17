package com.mindtravel.reduction.plugin.model.messages

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.settings.ModelEndpoint
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.RoutingChatGateway
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MessagesPluginTest {
    private data class Seen(val line: String, val headers: Map<String, String>, val body: JSONObject)

    /** A local endpoint that answers each connection with the next scripted reply and records what it was sent. */
    private class Endpoint(replies: List<Pair<Int, String>>) : AutoCloseable {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        private val seen = LinkedBlockingQueue<Seen>()
        val base get() = "http://127.0.0.1:${server.localPort}/v1"
        init {
            Thread({
                try {
                    for ((status, reply) in replies) server.accept().use { client ->
                        client.soTimeout = 5_000
                        val input = client.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) }.toChar())
                        val lines = head.trim().lines()
                        val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        val body = String(input.readNBytes(headers.getValue("content-length").toInt()), Charsets.UTF_8)
                        seen += Seen(lines.first(), headers, JSONObject(body))
                        val bytes = reply.toByteArray(Charsets.UTF_8)
                        client.getOutputStream().write(("HTTP/1.1 $status Fixture\r\nContent-Type: text/event-stream\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes)
                    }
                } catch (_: Exception) {}
            }, "fixture-messages-endpoint").apply { isDaemon = true }.start()
        }
        fun next(): Seen = checkNotNull(seen.poll(5, TimeUnit.SECONDS)) { "The endpoint received no request" }
        override fun close() = server.close()
    }

    private fun sse(type: String, data: JSONObject = JSONObject()) = "event: $type\ndata: ${data.put("type", type)}\n\n"
    private fun blockStart(index: Int, block: JSONObject) = sse("content_block_start", JSONObject().put("index", index).put("content_block", block))
    private fun blockDelta(index: Int, delta: JSONObject) = sse("content_block_delta", JSONObject().put("index", index).put("delta", delta))
    private fun blockStop(index: Int) = sse("content_block_stop", JSONObject().put("index", index))
    private fun ending(reason: String) = sse("message_delta", JSONObject().put("delta", JSONObject().put("stop_reason", reason))) + sse("message_stop")
    private val opening = sse("message_start", JSONObject().put("message", JSONObject().put("role", "assistant")))

    private val gateway = RoutingChatGateway.installed(listOf(MessagesPlugin()))
    private val tool = ToolSpec("lookup", "Read fixture", "topic", "Subject")
    private fun request(base: String, endpoint: ModelEndpoint = ModelEndpoint(protocol = "messages"),
                        options: ModelPluginOptions = ModelPluginOptions()) =
        ChatRequest("fixture-key", "fixture-model", emptyList(), emptyList(), modelPlugin = "ws-custom", apiBase = base,
            endpoint = endpoint, pluginOptions = options)

    /** Key order is not part of the wire contract. */
    private fun normal(json: String): String = com.mindtravel.reduction.runtime.api.CanonicalJson.canonical(
        if (json.trimStart().startsWith("[")) org.json.JSONArray(json) else JSONObject(json))

    @Test fun ownsNoProviderAndServesOnlyEntriesThatAskForTheProtocol() {
        val plugin = MessagesPlugin()
        assertEquals(emptySet<String>(), plugin.providers)
        assertEquals(setOf("messages"), plugin.adapters)
        assertThrows(ApiException::class.java) { gateway.openModelSession(request("http://127.0.0.1:9/v1", ModelEndpoint())) }
        plugin.validateOptions("ws-custom", ModelPluginOptions("ws-custom", JSONObject().put("max_tokens", 512)))
        assertThrows(ModelFailure::class.java) {
            plugin.validateOptions("ws-custom", ModelPluginOptions("ws-custom", JSONObject().put("top_p", 0.5)))
        }
    }

    @Test fun sendsAMessagesRequestAndReadsTheTextStream() {
        val reply = opening + blockStart(0, JSONObject().put("type", "text").put("text", "")) + sse("ping") +
            blockDelta(0, JSONObject().put("type", "text_delta").put("text", "Hello")) +
            blockDelta(0, JSONObject().put("type", "text_delta").put("text", "!")) + blockStop(0) + ending("end_turn")
        Endpoint(listOf(200 to reply)).use { endpoint ->
            val events = mutableListOf<ChatStreamEvent>()
            gateway.stream(request(endpoint.base, ModelEndpoint("messages", mapOf("X-Tenant" to "blue", "x-api-key" to "not-the-key"),
                "x-fixture-session"), ModelPluginOptions("ws-custom", JSONObject().put("max_tokens", 512))).copy(
                messages = listOf(ChatMessage(Role.SYSTEM, "Be brief."), ChatMessage(Role.USER, "Hi")))) { events += it }
            assertEquals(listOf(ChatStreamEvent.Content("Hello"), ChatStreamEvent.Content("!"),
                ChatStreamEvent.Finished("stop"), ChatStreamEvent.Done), events)
            val seen = endpoint.next()
            assertEquals("POST /v1/messages HTTP/1.1", seen.line)
            assertEquals("fixture-key", seen.headers["x-api-key"])
            assertFalse("The key travels in the key header only", seen.headers.containsKey("authorization"))
            assertEquals(MessagesEndpointGateway.PROTOCOL_VERSION, seen.headers[MessagesEndpointGateway.VERSION_HEADER])
            assertEquals("blue", seen.headers["x-tenant"])
            assertTrue(seen.headers.getValue("x-fixture-session").matches(Regex("[0-9a-f-]{36}")))
            assertEquals(setOf("model", "stream", "max_tokens", "system", "messages"), seen.body.keySet())
            assertEquals("fixture-model", seen.body.getString("model"))
            assertEquals(true, seen.body.getBoolean("stream"))
            assertEquals(512, seen.body.getInt("max_tokens"))
            assertEquals("Be brief.", seen.body.getString("system"))
            assertEquals(normal("""[{"role":"user","content":[{"type":"text","text":"Hi"}]}]"""), normal(seen.body.getJSONArray("messages").toString()))
        }
    }

    @Test fun streamsToolCallsAndReturnsThinkingBlocksWithTheToolResult() {
        val first = opening +
            blockStart(0, JSONObject().put("type", "thinking").put("thinking", "").put("signature", "")) +
            blockDelta(0, JSONObject().put("type", "thinking_delta").put("thinking", "private plan")) +
            blockDelta(0, JSONObject().put("type", "signature_delta").put("signature", "sig-1")) + blockStop(0) +
            blockStart(1, JSONObject().put("type", "text").put("text", "")) +
            blockDelta(1, JSONObject().put("type", "text_delta").put("text", "Checking.")) + blockStop(1) +
            blockStart(2, JSONObject().put("type", "tool_use").put("id", "toolu_1").put("name", "lookup").put("input", JSONObject())) +
            blockDelta(2, JSONObject().put("type", "input_json_delta").put("partial_json", "")) +
            blockDelta(2, JSONObject().put("type", "input_json_delta").put("partial_json", "{\"topic\":")) +
            blockDelta(2, JSONObject().put("type", "input_json_delta").put("partial_json", " \"tides\"}")) + blockStop(2) +
            ending("tool_use")
        val second = opening + blockStart(0, JSONObject().put("type", "text").put("text", "Done.")) + blockStop(0) + ending("end_turn")
        Endpoint(listOf(200 to first, 200 to second)).use { endpoint ->
            gateway.openModelSession(request(endpoint.base)).use { session ->
                val asked = listOf(ChatMessage(Role.SYSTEM, "Be brief."), ChatMessage(Role.USER, "Tides?"))
                val input = ModelInput(asked, listOf(tool), requirement = ToolRequirement.REQUIRED)
                assertEquals(ToolEnforcement.HOST_VALIDATED, session.negotiate(input).enforcement)
                val events = mutableListOf<ChatStreamEvent>()
                session.stream(input) { events += it }
                assertEquals(listOf(ChatStreamEvent.Content("Checking."),
                    ChatStreamEvent.ToolCallDelta(0, "toolu_1", "lookup", null),
                    ChatStreamEvent.ToolCallDelta(0, null, null, "{\"topic\":"),
                    ChatStreamEvent.ToolCallDelta(0, null, null, " \"tides\"}"),
                    ChatStreamEvent.Finished("tool_calls"), ChatStreamEvent.Done), events)
                val opened = endpoint.next().body
                assertFalse("A forced choice is refused by models that think", opened.has("tool_choice"))
                assertFalse(opened.has("temperature"))
                assertFalse(opened.has("thinking"))
                assertEquals(normal("""[{"name":"lookup","description":"Read fixture","input_schema":{"type":"object",""" +
                    """"properties":{"topic":{"type":"string","description":"Subject"}},"required":["topic"]}}]"""),
                    normal(opened.getJSONArray("tools").toString()))

                val call = ToolCall("toolu_1", "lookup", "{\"topic\": \"tides\"}")
                val continued = asked + ChatMessage(Role.ASSISTANT, "Checking.", listOf(call)) +
                    ChatMessage(Role.TOOL, "high at noon", toolCallId = "toolu_1")
                val answer = mutableListOf<ChatStreamEvent>()
                session.stream(ModelInput(continued, listOf(tool))) { answer += it }
                assertEquals(listOf(ChatStreamEvent.Content("Done."), ChatStreamEvent.Finished("stop"), ChatStreamEvent.Done), answer)
                val turns = endpoint.next().body.getJSONArray("messages")
                assertEquals(3, turns.length())
                assertEquals(normal("""{"role":"assistant","content":[{"type":"thinking","thinking":"private plan","signature":"sig-1"},""" +
                    """{"type":"text","text":"Checking."},{"type":"tool_use","id":"toolu_1","name":"lookup","input":{"topic":"tides"}}]}"""),
                    normal(turns.getJSONObject(1).toString()))
                assertEquals(normal("""{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"high at noon"}]}"""),
                    normal(turns.getJSONObject(2).toString()))

                // The kept reply survives a new session, and a changed call is refused instead of sent.
                val exported = checkNotNull(session.exportContinuation())
                gateway.openModelSession(request(endpoint.base)).use { it.importContinuation(exported) }
                val changed = asked + ChatMessage(Role.ASSISTANT, "Checking.", listOf(call.copy(arguments = "{}"))) +
                    ChatMessage(Role.TOOL, "x", toolCallId = "toolu_1")
                assertThrows(ModelFailure::class.java) { session.stream(ModelInput(changed, listOf(tool))) {} }
            }
        }
    }

    @Test fun reportsAStreamErrorAnHttpErrorAndATruncatedReply() {
        val failing = opening + sse("error", JSONObject().put("error", JSONObject().put("type", "overloaded_error").put("message", "Overloaded")))
        val truncated = opening + blockStart(0, JSONObject().put("type", "text").put("text", "")) +
            blockDelta(0, JSONObject().put("type", "text_delta").put("text", "part")) + blockStop(0) + ending("max_tokens")
        val refused = """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""
        Endpoint(listOf(200 to failing, 401 to refused, 200 to truncated)).use { endpoint ->
            val ask = request(endpoint.base).copy(messages = listOf(ChatMessage(Role.USER, "Hi")))
            assertEquals("Overloaded", assertThrows(ModelFailure::class.java) { gateway.stream(ask) {} }.message)
            assertTrue(assertThrows(ApiException::class.java) { gateway.stream(ask) {} }.message.orEmpty().contains("401"))
            val events = mutableListOf<ChatStreamEvent>()
            assertThrows(ModelFailure::class.java) { gateway.stream(ask) { events += it } }
            assertEquals(listOf(ChatStreamEvent.Content("part"), ChatStreamEvent.Finished("length")), events)
        }
    }

    @Test fun mapsPicturesLaterSystemTextAndParallelToolResults() {
        val calls = listOf(ToolCall("a", "lookup", "{\"topic\":\"x\"}"), ToolCall("b", "lookup", "not json"))
        val wire = messagesWire(listOf(
            ChatMessage(Role.SYSTEM, "One."), ChatMessage(Role.SYSTEM, "Two."),
            ChatMessage(Role.USER, "Look", images = listOf(ChatImage("p.png", "image/png", "QUJD"))),
            ChatMessage(Role.ASSISTANT, null, calls),
            ChatMessage(Role.TOOL, "ra", toolCallId = "a"), ChatMessage(Role.TOOL, "", toolCallId = "b"),
            ChatMessage(Role.SYSTEM, "Note."), ChatMessage(Role.USER, "Next")))
        assertEquals("One.\n\nTwo.", wire.system)
        assertEquals(normal("""[{"role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"QUJD"}},""" +
            """{"type":"text","text":"Look"}]},""" +
            """{"role":"assistant","content":[{"type":"tool_use","id":"a","name":"lookup","input":{"topic":"x"}},""" +
            """{"type":"tool_use","id":"b","name":"lookup","input":{}}]},""" +
            """{"role":"user","content":[{"type":"tool_result","tool_use_id":"a","content":"ra"},{"type":"tool_result","tool_use_id":"b"},""" +
            """{"type":"text","text":"Note."},{"type":"text","text":"Next"}]}]"""), normal(wire.messages.toString()))
    }

    @Test fun aToolCallWhoseInputArrivesWholeStillYieldsJsonArguments() {
        val parser = MessagesStreamParser()
        val events = listOf(
            blockStart(0, JSONObject().put("type", "tool_use").put("id", "t1").put("name", "lookup").put("input", JSONObject().put("topic", "x"))),
            blockStop(0),
            blockStart(1, JSONObject().put("type", "tool_use").put("id", "t2").put("name", "lookup").put("input", JSONObject())),
            blockStop(1)).flatMap { frame -> frame.lines().flatMap(parser::parse) }
        assertEquals(listOf(ChatStreamEvent.ToolCallDelta(0, "t1", "lookup", null),
            ChatStreamEvent.ToolCallDelta(0, null, null, "{\"topic\":\"x\"}"),
            ChatStreamEvent.ToolCallDelta(1, "t2", "lookup", null),
            ChatStreamEvent.ToolCallDelta(1, null, null, "{}")), events)
        assertTrue(endsMessageStream("data: {\"type\": \"message_stop\"}"))
        assertFalse(endsMessageStream("event: message_stop"))
    }
}
