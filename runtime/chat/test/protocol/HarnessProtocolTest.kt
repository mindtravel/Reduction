package com.mindtravel.reduction.runtime.chat.protocol

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.chat.model.modelBinding
import com.mindtravel.reduction.runtime.chat.model.openModelSession
import com.mindtravel.reduction.runtime.chat.model.streamBound



import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HarnessProtocolTest {
    private val api = ModelApi("http://localhost/v1", "fixture", "local-key")
    private fun roles(id: String) = RoleModelProfile(id, ModelPlugins.configurable.associateWith { api })
        .let { RoleModels(it,it,it) }
    private val declaration = JSONObject("""{"type":"function","name":"fixture","parameters":{"type":"object","properties":{"values":{"type":"array","items":{"enum":["a","b"]}}},"additionalProperties":false},"strict":true}""")
    private fun input() = JSONObject().put("version", 1).put("role", "staff").put("tools", JSONArray().put(declaration))
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "问")))
    private fun gateway(block: (ChatRequest,(ChatStreamEvent)->Unit)->Unit) = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent)->Unit) = block(request,onEvent)
    }
    @Test fun allProfilesCarryOpaqueAdapterContinuationWithoutHarnessProviderBranches() {
        for ((profile, owner) in listOf("codex-sol" to "codex", "dot-astra" to "gpt-dot", "deepseek" to "deepseek", "dsh" to "dsh")) {
            val data = input()
            var closes = 0
            val g = object : ModelSessionGateway {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
                override fun openModelSession(request: ChatRequest): ModelSession = object : ModelSession {
                    override val binding = modelBinding(request)
                    private var state: ModelContinuation? = null
                    override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.AUTO)
                    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                        assertEquals(profile, request.modelPlugin)
                        assertEquals(declaration.getJSONObject("parameters").toString(), input.tools.single().toResponsesJson().getJSONObject("parameters").toString())
                        if (input.messages.last().role == Role.USER) {
                            state = ModelContinuation(binding, "fixture private continuation")
                            emit(ChatStreamEvent.ToolCallDelta(0,"call1","fixture","{}"))
                            emit(ChatStreamEvent.Finished("tool_calls"))
                        } else {
                            assertEquals("call1", input.messages.last().toolCallId)
                            assertEquals("fixture private continuation", state?.payload)
                            emit(ChatStreamEvent.Content("已处理"))
                            emit(ChatStreamEvent.Finished("stop"))
                        }
                        emit(ChatStreamEvent.Done)
                    }
                    override fun importContinuation(value: ModelContinuation) { assertEquals(binding, value.binding); state = value }
                    override fun exportContinuation() = state
                    override fun close() { closes++ }
                }
            }
            val first = HarnessProtocol.respond(data, roles(profile), g, CancelSignal())
            assertEquals(owner,first.getString("provider"))
            val msg = first.getJSONObject("message")
            assertTrue(msg.has("continuation"))
            assertFalse(msg.getJSONObject("continuation").has("reasoning_content"))
            assertEquals("", msg.getString("content"))
            data.getJSONArray("messages").put(msg).put(JSONObject().put("role","tool").put("tool_call_id","call1").put("content","结果"))
            assertEquals("已处理", HarnessProtocol.respond(data, roles(profile), g, CancelSignal()).getJSONObject("message").getString("content"))
            assertEquals(2, closes)
        }
    }
    @Test fun rejectsForeignOptionsReservedFieldsAndOrphanOutputsBeforeDispatch() {
        val unused = gateway { _,_ -> fail("invalid request reached a provider") }
        for (bad in listOf(input().put("version",2), input().put("extensions", JSONObject().put("gpt-dot",JSONObject())),
            input().put("extensions",JSONObject().put("deepseek", JSONObject().put("tools",JSONArray()))),
            input().put("apiKey","other"),input().apply {
                getJSONArray("messages").put(JSONObject().put("role","tool").put("tool_call_id","unknown").put("content","value"))
            })) assertThrows(IllegalArgumentException::class.java) { HarnessProtocol.respond(bad,roles("deepseek"),unused,CancelSignal()) }
    }
}
