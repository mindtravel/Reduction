package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompletionsReasoningTest {
    private val credentials = "fixture-auth"
    private val tool = object : ChatTool {
        override val spec = ToolSpec("lookup", "Read fixture", "topic", "Subject")
        override fun execute(argumentsJson: String) = "result-" + JSONObject(argumentsJson).getString("topic")
    }

    private fun frame(delta: JSONObject, finish: String? = null) =
        "data: " + JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
            .put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL))) + "\n\n"

    /**
     * Some completion providers return `reasoning_content` without offering DeepSeek's thinking
     * option. The catalogue says which, so the session replays the private state and sends no
     * provider-specific option the model did not ask for.
     */
    @Test fun aProviderThatReturnsReasoningContentReplaysItWithoutThinkingOptions() {
        val provider = requireNotNull(ModelPlugins.providers.firstOrNull { it.reasoningContent && !it.thinking }) {
            "需要一个返回 reasoning_content 且没有 thinking 选项的提供方"
        }
        val wire = mutableListOf<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val outgoing = chain.request()
            assertEquals("/v1/chat/completions", outgoing.url.encodedPath)
            assertEquals("Bearer $credentials", outgoing.header("Authorization"))
            val buffer = Buffer()
            outgoing.body!!.writeTo(buffer)
            val body = JSONObject(buffer.readUtf8())
            wire += body
            assertEquals(256, body.getInt("max_tokens"))
            assertFalse("No thinking option may be sent to ${provider.id}", body.has("thinking"))
            assertFalse("No reasoning effort may be sent to ${provider.id}", body.has("reasoning_effort"))
            val response = if (wire.size == 1) {
                val call = JSONObject().put("index", 0).put("id", "call-1")
                    .put("function", JSONObject().put("name", "lookup")
                        .put("arguments", "{\"summary\":\"Read fixture\",\"topic\":\"one\"}"))
                frame(JSONObject().put("reasoning_content", "private-state")
                    .put("tool_calls", JSONArray().put(call)), "tool_calls") + "data: [DONE]\n\n"
            } else {
                val assistant = body.getJSONArray("messages").getJSONObject(1)
                assertEquals("private-state", assistant.getString("reasoning_content"))
                assertEquals("call-1", assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
                frame(JSONObject().put("content", "visible"), "stop") + "data: [DONE]\n\n"
            }
            Response.Builder().request(outgoing).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val gateway = CompletionsGateway(ModelHttp(client, "https://fixture.invalid/v1"))
        val request = ChatRequest(credentials, provider.defaultModel, listOf(ChatMessage(Role.USER, "fixture")), emptyList(),
            modelPlugin = provider.id,
            pluginOptions = ModelPluginOptions(provider.id, JSONObject().put("max_tokens", 256)))
        var answer = ""
        ChatSession(gateway).run(request, ToolRegistry(listOf(tool)), object : ChatCallbacks {
            override fun onToken(text: String) {}
            override fun onToolStarted(name: String, summary: String, arguments: String) {}
            override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) {
                assertTrue(success)
            }
            override fun onCompleted(text: String) { answer = text }
            override fun onFailed(message: String) { throw AssertionError(message) }
        })
        assertEquals("visible", answer)
        assertEquals(2, wire.size)
    }
}
