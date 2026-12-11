package com.mindtravel.reduction.plugin.model.deepseek

import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.plugin.model.support.validatedCompletionOptions

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ToolLifetime




import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.http.ModelHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeepSeekPluginTest {
    private val credentials = "fixture-auth"
    private val tool = object : ChatTool {
        override val spec = ToolSpec("lookup", "Read fixture", "topic", "Subject")
        override fun execute(argumentsJson: String) = "result-" + JSONObject(argumentsJson).getString("topic")
    }
    private fun gateway(answer: (JSONObject) -> String): ChatGateway {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val outgoing = chain.request()
            assertEquals("/v1/chat/completions", outgoing.url.encodedPath)
            assertEquals("Bearer $credentials", outgoing.header("Authorization"))
            val buffer = Buffer()
            outgoing.body!!.writeTo(buffer)
            val result = answer(JSONObject(buffer.readUtf8()))
            Response.Builder().request(outgoing).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(result.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        return CompletionsGateway(ModelHttp(client, "https://fixture.invalid/v1"))
    }
    private fun frame(delta: JSONObject, finish: String? = null) =
        "data: " + JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
            .put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL))) + "\n\n"

    @Test fun roleOptionsAndThinkingSurviveToolRoundsForDeepSeek() {
        // Capabilities come from the catalogue, so a new thinking provider needs no edit here.
        val providers = ModelPlugins.providers.filter { it.thinking && "high" in it.reasoningEfforts }.map { it.id }
        assertTrue(providers.isNotEmpty())
        for (provider in providers) {
            val api = JSONObject().put("key", credentials).put("baseUrl", "https://fixture.invalid/v1").put("model", "fixture")
            val fields = JSONObject("""{"max_tokens":521,"top_p":0.6,"thinking":{"type":"enabled"},"reasoning_effort":"high","stream_options":{"include_usage":true},"stop":["end"]}""")
            val config = JSONObject().put("plugin",provider)
            // Every provider the catalogue lets a role configure has an entry; only the selected
            // one carries options. Read the list from the catalogue so a new provider needs no edit here.
            for (id in ModelPlugins.configurable) config.put(id,
                if (id == provider) JSONObject(api.toString()).put("pluginOptions", fields)
                else JSONObject().put("baseUrl", "").put("model", "").put("key", ""))
            val model = RoleModelProfile.read(config)
            assertTrue(config.similar(model.toJson()))
            val wire = mutableListOf<JSONObject>()
            val gateway = gateway { body ->
                wire += body
                for (key in fields.keys()) assertEquals(fields.get(key).toString(), body.get(key).toString())
                assertEquals("fixture", body.getString("model"))
                assertEquals("lookup", body.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
                if (wire.size == 1) {
                    val delta = JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("index",0).put("id","call-1")
                        .put("function", JSONObject().put("name","lookup").put("arguments","{\"summary\":\"Read fixture\",\"topic\":\"one\"}"))))
                    frame(JSONObject().put("reasoning_content","private-")) + frame(delta.put("reasoning_content","state"),"tool_calls") + "data: [DONE]\n\n"
                } else {
                    val messages = body.getJSONArray("messages")
                    val assistant = messages.getJSONObject(1)
                    assertEquals("private-state",assistant.getString("reasoning_content"))
                    assertEquals("call-1",assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
                    val result = messages.getJSONObject(2)
                    assertEquals("tool",result.getString("role"))
                    assertEquals("call-1",result.getString("tool_call_id"))
                    assertEquals("result-one",result.getString("content"))
                    frame(JSONObject().put("content","visible"),"stop") + "data: [DONE]\n\n"
                }
            }
            var tokens = ""
            val request = ChatRequest(credentials,"fixture",listOf(ChatMessage(Role.USER,"fixture")),emptyList(),
                modelPlugin=provider, pluginOptions=model.api()!!.pluginOptions)
            ChatSession(gateway).run(request, ToolRegistry(listOf(tool)), object : ChatCallbacks {
                override fun onToken(text:String) { tokens += text }
                override fun onToolStarted(name:String,summary:String,arguments:String) {}
                override fun onToolFinished(name:String,durationMs:Long,success:Boolean,result:String, handedTo: String?) { assertTrue(success) }
                override fun onCompleted(text:String) { assertEquals("visible",text) }
                override fun onFailed(message:String) { fail(message) }
            })
            assertEquals("visible",tokens)
            assertEquals(2,wire.size)
        }
    }

    @Test fun optionsRespectScopeAndRejectInvalidValuesBeforeHttp() {
        val options = ModelPluginOptions("deepseek",JSONObject().put("thinking",JSONObject().put("type","enabled")))
        assertEquals(0,validatedCompletionOptions("other",options).length())
        for (json in listOf("""{"thinking":{"type":"enabled","key":"secret"}}""","""{"max_tokens":"42"}""",
            """{"top_p":0}""","""{"stop":[""]}""","""{"stream_options":{"include_usage":"yes"}}""","""{"wrong":1}""")) {
            assertEquals(ModelFailureKind.UNSUPPORTED, assertThrows(ModelFailure::class.java) { validatedCompletionOptions("deepseek", ModelPluginOptions("deepseek", JSONObject(json))) }.kind)
        }
    }

    @Test fun lastRoundCanDisableFurtherToolsWithoutDroppingPriorReasoning() {
        ToolLifetime.Run().use { run ->
            var sampled = false
            val gateway = gateway { body ->
                if (!sampled) {
                    sampled = true
                    frame(JSONObject().put("reasoning_content","prior-state").put("tool_calls",JSONArray().put(JSONObject()
                        .put("index",0).put("id","ref").put("function",JSONObject().put("name","lookup").put("arguments","{\"topic\":\"one\"}")))), "tool_calls") + "data: [DONE]\n\n"
                } else {
                assertFalse(body.has("tools"))
                assertFalse(body.has("tool_choice"))
                val messages = body.getJSONArray("messages")
                assertEquals("prior-state",messages.getJSONObject(1).getString("reasoning_content"))
                assertEquals("ref",messages.getJSONObject(2).getString("tool_call_id"))
                frame(JSONObject().put("content","complete"),"stop") + "data: [DONE]\n\n"
                }
            }
            gateway.stream(ChatRequest(credentials, "fixture", listOf(ChatMessage(Role.USER,"start")), listOf(tool.spec),
                modelPlugin="deepseek",toolLifetime=run)) {}
            gateway.stream(ChatRequest(credentials,"fixture",listOf(ChatMessage(Role.USER,"start"),
                ChatMessage(Role.ASSISTANT,toolCalls=listOf(ToolCall("ref","lookup","{\"topic\":\"one\"}"))),
                ChatMessage(Role.TOOL,"result",toolCallId="ref")),emptyList(),modelPlugin="deepseek",toolLifetime=run)) {}
        }
    }

    @Test fun truncatedStreamCannotCommitACompleteLookingToolDeclaration() {
        ToolLifetime.Run().use { lifetime ->
            val gateway = gateway {
                frame(JSONObject().put("reasoning_content","do not persist").put("tool_calls",JSONArray().put(JSONObject()
                    .put("index",0).put("id","incomplete").put("function",JSONObject().put("name","lookup").put("arguments","{}")))), "tool_calls")
            }
            val request = ChatRequest(credentials, "fixture",listOf(ChatMessage(Role.USER,"fixture")),listOf(tool.spec),
                modelPlugin="deepseek",toolLifetime=lifetime)
            assertEquals(ModelFailureKind.INCOMPLETE, assertThrows(ModelFailure::class.java) { gateway.stream(request) {} }.kind)
            assertNull(lifetime.exportContinuation())
        }
    }
}
