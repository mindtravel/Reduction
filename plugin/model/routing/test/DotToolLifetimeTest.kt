package com.mindtravel.reduction.plugin.model.routing

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime
import com.mindtravel.reduction.runtime.chat.model.toModelInput




import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class DotToolLifetimeTest {
    private val spec = ToolSpec("lookup", "lookup", emptyList())
    private fun request() = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER,"question")),listOf(spec),
        turnId="same-turn", modelPlugin="dot-astra")

    private class Transport(val reply: (JSONObject,CancelSignal) -> ModelTransportResponse) {
        val requests = mutableListOf<JSONObject>()
        val releases = mutableListOf<String>()
        val signals = mutableListOf<CancelSignal>()
        var releaseFailure = false
        val gateway = RoutingChatGateway.builtIn(object : ChatGateway {
            override fun stream(request:ChatRequest,onEvent:(ChatStreamEvent)->Unit) = error("Unexpected route")
        }) { body, signal, _ ->
            val packet = JSONObject(body.toString(Charsets.UTF_8))
            if (packet.has("dots_release_tool_lease")) {
                assertEquals(setOf("dots_release_tool_lease"),packet.keySet())
                releases += packet.getString("dots_release_tool_lease")
                signals += signal
                signal.ensureActive()
                if (releaseFailure) throw NetworkException("fixture release failure")
                ("{}" withStatus 200)
            } else {
                requests += packet
                reply(packet,signal)
            }
        }
    }

    private open class Sink : ChatCallbacks {
        var outcome = ""
        val retries = mutableListOf<Int>()
        override fun onToken(text:String) {}
        override fun onCompleted(text:String) { outcome=text }
        override fun onFailed(message:String) { outcome=message }
        override fun onToolStarted(name:String,summary:String,arguments:String,announce:Boolean) {}
        override fun onToolFinished(name:String,durationMs:Long,success:Boolean,result:String) {}
        override fun onAwaitingNotification(projects:List<String>) { outcome="waiting" }
        override fun onRetrying(attempt:Int, attempts:Int) { retries += attempt }
    }

    private fun registry(action:()->ToolExecution = { ToolExecution("material") }) = ToolRegistry(listOf(object : ChatTool {
        override val spec = this@DotToolLifetimeTest.spec
        override fun execute(argumentsJson:String) = error("use structured outcome")
        override fun executeWithOutcome(argumentsJson:String) = action()
    }))

    private fun token(request:JSONObject) = request.getJSONObject("metadata").getString("dots_tool_lease")
    private fun completed(tool:Boolean, echo:String? = null):ModelTransportResponse {
        val item = if (tool) JSONObject().put("type","function_call").put("name","lookup").put("arguments","{\"summary\":\"Look up fixture\"}").put("call_id","call1")
            else JSONObject().put("type","message").put("content",JSONArray().put(JSONObject().put("type","output_text").put("text","done")))
        val response = JSONObject().put("output",JSONArray().put(item))
        if (echo != null) response.put("metadata",JSONObject().put("dots_tool_lease",echo))
        return "data: " + JSONObject().put("type","response.completed").put("response",response) + "\n\n" withStatus 200
    }
    private fun failed(code:String,message:String,type:String? = null):ModelTransportResponse {
        val error = JSONObject().put("code",code).put("message",message).apply { if (type != null) put("type",type) }
        return "data: " + JSONObject().put("type","response.failed").put("response",JSONObject().put("error",error)) + "\n\n" withStatus 200
    }

    @Test fun directStructuredToolsEndWithOneResponseAndPlainTextHasNoMetadata() {
        val http = Transport { _,_ -> completed(tool=false) }
        http.gateway.stream(request()) {}
        http.gateway.stream(request().copy(tools=emptyList())) {}
        val tagged = http.requests.first().getJSONObject("metadata")
        assertEquals(setOf("dots_tool_lifetime"),tagged.keySet())
        assertEquals("response",tagged.getString("dots_tool_lifetime"))
        assertFalse(http.requests.last().has("metadata"))
        assertTrue(http.releases.isEmpty())
    }

    @Test fun eachRunHasItsOwnLeaseAndNormalContinuationFinishesWithoutRelease() {
        var round = 0
        val http = Transport { packet,_ ->
            val id = token(packet)
            assertTrue(id.matches(Regex("[0-9a-f]{32,}")))
            if (round++ % 2 == 0) completed(true,id) else {
                assertTrue(packet.getJSONArray("input").toString().contains("function_call_output"))
                completed(false,id)
            }
        }
        val session = ChatSession(http.gateway)
        val same = request()
        repeat(2) {
            val sink = Sink()
            session.run(same,registry(),sink)
            assertEquals("done",sink.outcome)
        }
        val tokens = http.requests.map(::token)
        assertEquals(4,tokens.size)
        assertEquals(tokens[0],tokens[1])
        assertEquals(tokens[2],tokens[3])
        assertNotEquals(tokens[0],tokens[2])
        assertTrue(http.releases.isEmpty())
    }

    @Test fun oneAcknowledgedLeaseIsReleasedWhenTheToolLoopExitsEarlyEvenThroughTheBufferedGateway() {
        for (exit in listOf("yield","waiting","cancel-tool","cancel-response")) {
            val request=request()
            val http=Transport { packet,signal ->
                completed(true,token(packet)).also { if(exit=="cancel-response")signal.cancel() }
            }
            // Chief's retry boundary buffers complete events before handing them to the loop.
            val buffered=object:ChatGateway {
                override fun stream(request:ChatRequest,onEvent:(ChatStreamEvent)->Unit) {
                    buildList { http.gateway.stream(request) { add(it) } }.forEach(onEvent)
                }
            }
            val sink=object:Sink() { override fun yieldAfterTools()=exit=="yield" }
            val tools=registry {
                if(exit=="cancel-tool")request.cancellation.cancel()
                if(exit=="waiting")ToolExecution("queued",true,"fixture") else ToolExecution("answer")
            }
            val session=ChatSession(buffered)
            http.releaseFailure = true
            if(exit.startsWith("cancel")) {
                val failure = assertThrows(CancellationException::class.java) { session.run(request,tools,sink) }
                assertEquals(ModelFailureKind.CLEANUP_FAILED, (failure.suppressed.single() as ModelFailure).kind)
            } else {
                val failure = assertThrows(ModelFailure::class.java) { session.run(request,tools,sink) }
                assertEquals(ModelFailureKind.CLEANUP_FAILED, failure.kind)
            }
            if(exit=="waiting") assertEquals(exit,sink.outcome)
            assertEquals(exit,listOf(token(http.requests.single())),http.releases)
            assertNotSame(request.cancellation,http.signals.single())
        }
    }

    @Test fun foreignAcknowledgementsCannotAuthorizeToolsAndOnlyTheRequestedLeaseIsReleased() {
        for (echo in listOf(null,"f".repeat(32))) {
            val http=Transport { _,_ -> completed(true,echo) }
            var executions = 0
            val sink = Sink()
            ChatSession(http.gateway).run(request(),registry { executions++; ToolExecution("unexpected") },sink)
            assertEquals(0, executions)
            assertTrue(sink.outcome.contains("回执与请求不匹配"))
            assertEquals(listOf(token(http.requests.single())), http.releases)
            assertFalse(http.releases.contains(echo))
        }
    }

    @Test fun toolFreeFinalReplyReleasesThePreviousLeaseBeforeSending() {
        lateinit var http: Transport
        http = Transport { packet,_ ->
            if (packet.has("tools")) completed(true,token(packet)) else {
                assertEquals(listOf(token(http.requests.first())), http.releases)
                assertFalse(packet.has("metadata"))
                assertFalse(packet.has("tool_choice"))
                assertEquals("material", packet.getJSONArray("input").let { it.getJSONObject(it.length()-1).getString("output") })
                completed(false)
            }
        }
        var answer = ""
        ToolLifetime.Run().use { lifetime ->
            val actualRegistry = registry()
            val bound = request().copy(requireTool = true, toolLifetime = lifetime, tools = actualRegistry.specs())
            val model = lifetime.session(http.gateway, bound)
            val response = com.mindtravel.reduction.runtime.lifecycle.loop.ModelResponseCollector.collect(model, bound.toModelInput())
            val call = response.calls.single()
            val actual = actualRegistry.executeWithOutcome(call.name, call.arguments, call.id)
            val finalRequest = bound.copy(tools = emptyList(), requireTool = false,
                messages = bound.messages + ChatMessage(Role.ASSISTANT, response.content, response.calls) +
                    ChatMessage(Role.TOOL, actual.text, toolCallId = call.id))
            answer = com.mindtravel.reduction.runtime.lifecycle.loop.ModelResponseCollector.collect(model, finalRequest.toModelInput()).content
        }
        assertEquals("done", answer)
        assertEquals(2, http.requests.size)
        assertEquals(listOf(token(http.requests.first())), http.releases)
    }

    @Test fun acknowledgedLeaseIsReleasedWhenAnIncompleteContinuationStopsWithoutReplay() {
        var round=0
        val http=Transport { packet,_ ->
            if(round++==0)completed(true,token(packet)) else ("data: [DONE]\n" withStatus 200)
        }
        val sink=Sink()
        assertEquals(ModelFailureKind.INCOMPLETE, assertThrows(ModelFailure::class.java) {
            ChatSession(http.gateway,pause={}).run(request(),registry(),sink)
        }.kind)
        assertTrue(sink.retries.isEmpty())
        assertEquals(2,http.requests.size)
        assertEquals(http.requests.map(::token).distinct(),http.releases)
        assertEquals(1,http.releases.size)
    }

    @Test fun resetWhileAwaitingAResponseRetriesTheSameRound() {
        for (code in listOf("dot_upstream_error","ECONNRESET")) {
            var attempts = 0
            val http = Transport { _,_ ->
                if (attempts++ == 0) failed(code,"read ECONNRESET") else completed(tool=false)
            }
            val sink = Sink()
            ChatSession(http.gateway,pause={}).run(request(),registry(),sink)
            assertEquals(listOf(2),sink.retries)
            assertEquals(2,http.requests.size)
            assertEquals(1,http.requests.map(::token).distinct().size)
        }
        val http = Transport { _,_ -> failed("invalid_request_error","read ECONNRESET") }
        val error = assertThrows(ApiException::class.java) { ChatSession(http.gateway,pause={}).run(request(),registry(),Sink()) }
        assertFalse(error is NetworkException)
        assertEquals(1,http.requests.size)
    }

    @Test fun websocketHandshakeAndWriteFailuresRetryOnlyThePendingContinuation() {
        for ((code, message) in listOf("dot_upstream_error" to "WebSocket handshake timeout",
                "dot_upstream_error" to "Local proxy connection timed out",
                "UPSTREAM_RPC_TIMEOUT" to "Upstream RPC timeout: thread/start",
                "ECONNABORTED" to "write ECONNABORTED", "dot_upstream_error" to "write ECONNABORTED")) {
            var attempt = 0
            var executions = 0
            val http = Transport { packet, _ ->
                when (attempt++) {
                    0 -> completed(true, token(packet))
                    1 -> failed(code, message, "server_error")
                    else -> completed(false, token(packet))
                }
            }
            val sink = Sink()
            ChatSession(http.gateway, pause = {}).run(request(), registry { executions++; ToolExecution("receipt") }, sink)
            assertEquals("done", sink.outcome)
            assertEquals(listOf(2), sink.retries)
            assertEquals(1, executions)
            assertEquals(3, http.requests.size)
            assertEquals(1, http.requests.map(::token).distinct().size)
            assertEquals(http.requests[1].toString(), http.requests[2].toString())
            val output = http.requests[2].getJSONArray("input").let { it.getJSONObject(it.length()-1) }
            assertEquals("function_call_output", output.getString("type"))
            assertEquals("call1", output.getString("call_id"))
            assertEquals("receipt", output.getString("output"))
            assertTrue(http.releases.isEmpty())
        }
    }

    @Test fun threadCreationTimeoutRequiresTheMatchingRpcCodeAndMethod() {
        for ((code, method, type) in listOf(
            Triple("UPSTREAM_RPC_TIMEOUT", "turn/start", "server_error"),
            Triple("UPSTREAM_RPC_TIMEOUT", "item/tool/call", "server_error"),
            Triple("dot_upstream_error", "thread/start", "server_error"),
            Triple("UPSTREAM_RPC_TIMEOUT", "thread/start", "invalid_request_error")
        )) {
            val http = Transport { _,_ -> failed(code, "Upstream RPC timeout: " + method, type) }
            val error = assertThrows(ApiException::class.java) { ChatSession(http.gateway, pause = {}).run(request(), registry(), Sink()) }
            assertFalse(error is NetworkException)
            assertEquals(if (type == "invalid_request_error") ModelFailureKind.INVALID_INPUT else ModelFailureKind.PROVIDER_FAILURE,
                (error as ModelFailure).kind)
            assertEquals(1, http.requests.size)
        }
    }

    @Test fun websocketFailureTextCannotReclassifyRequestErrorsOrReplayVisibleOutput() {
        for (message in listOf("WebSocket handshake timeout", "write ECONNABORTED", "Local proxy connection timed out")) {
            for ((code, type) in listOf("invalid_request_error" to "server_error", "invalid_value" to "invalid_request_error",
                    "dot_upstream_error" to "invalid_request_error", "" to "invalid_request_error")) {
                val http = Transport { _,_ -> failed(code, message, type) }
                val error = assertThrows(ApiException::class.java) { ChatSession(http.gateway, pause = {}).run(request(), registry(), Sink()) }
                assertFalse(error is NetworkException)
                assertEquals(ModelFailureKind.INVALID_INPUT, (error as ModelFailure).kind)
                assertEquals(1, http.requests.size)
            }
            val unrelated = Transport { _,_ -> failed("dot_upstream_error", "bad argument: " + message) }
            val other = assertThrows(ApiException::class.java) { ChatSession(unrelated.gateway, pause = {}).run(request(), registry(), Sink()) }
            assertFalse(other is NetworkException)
            assertEquals(ModelFailureKind.PROVIDER_FAILURE, (other as ModelFailure).kind)
            assertEquals(1, unrelated.requests.size)
            var attempts = 0
            val partial = GptDotModelPlugin({ _, _, _ -> error("Unexpected buffered transport") }) { _, _, _, onText ->
                attempts++
                onText("data: {\"type\":\"response.output_text.delta\",\"delta\":\"visible\"}\n\n")
                failed("dot_upstream_error", message, "server_error")
            }
            val sink = Sink()
            assertThrows(NetworkException::class.java) { ChatSession(partial, pause = {}).run(request(), registry(), sink) }
            assertEquals(1, attempts)
            assertTrue(sink.retries.isEmpty())
        }
    }

    @Test fun capacitySignalsRetryWithinBudgetAndOtherErrorsKeepTheirMeaning() {
        val legacy="Too many active Codex tool sessions"
        for (response in listOf(failed("rate_limit_exceeded","at capacity"),failed("server_error",legacy),
                failed("",legacy),"""{"error":{"code":"rate_limit_exceeded"}}""" + "\n" withStatus 429)) {
            val http=Transport { _,_ -> response }
            val sink=Sink()
            val error=assertThrows(NetworkException::class.java) { ChatSession(http.gateway,pause={}).run(request(),registry(),sink) }
            assertTrue(error.message.orEmpty().contains("暂时繁忙"))
            assertEquals(listOf(2,3),sink.retries)
            assertEquals(3,http.requests.size)
            assertEquals(http.requests.map(::token).distinct(), http.releases)
        }
        val http=Transport { _,_ -> failed("invalid_request_error",legacy+".") }
        val error=assertThrows(ApiException::class.java) { ChatSession(http.gateway,pause={}).run(request(),registry(),Sink()) }
        assertFalse(error is NetworkException)
        assertEquals(1,http.requests.size)
        assertTrue(error.message.orEmpty().endsWith(legacy+"."))
    }
}

private infix fun String.withStatus(code: Int) = com.mindtravel.reduction.runtime.api.model.ModelTransportResponse(code, body = this)
