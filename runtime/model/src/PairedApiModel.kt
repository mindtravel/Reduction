package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolArguments
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.readModelContinuation
import com.mindtravel.reduction.runtime.api.model.validateModelCallEnvelope

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import org.json.JSONArray
import org.json.JSONObject

enum class PairedModelRole(val wire: String) {
    ASSISTANT("assistant"), ORCHESTRATOR("orchestrator");
    fun select(roles: RoleModels): RoleModelProfile = if (this == ASSISTANT) roles.assistant else roles.orchestrator
}

/** The phone forwards opaque continuation envelopes; the desktop owns credentials and provider rules. */
data class PairedApiModel(
    val role: PairedModelRole,
    val plugin: String,
    val model: String,
    val capabilities: ModelCapabilities
) {
    fun gateway(exchange: (ByteArray, CancelSignal, com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, (String) -> Unit) -> String): ChatGateway =
        object : ModelSessionGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
            override fun openModelSession(request: ChatRequest): ModelSession {
                require(request.modelPlugin == plugin && request.model == model)
                return object : ModelSession {
                    override val binding = modelBinding(request)
                    private val continuations = linkedMapOf<String, JSONObject>()
                    private var closed = false
                    private fun checkOpen() {
                        if (closed) throw ModelFailure(ModelFailureKind.CLOSED, "配对模型会话已关闭")
                    }
                    override fun negotiate(input: ModelInput): ModelPlan {
                        checkOpen()
                        capabilities.check(input)
                        if (input.requirement == ToolRequirement.REQUIRED && input.tools.isEmpty())
                            throw ModelFailure(ModelFailureKind.INVALID_INPUT, "必需工具调用没有声明工具")
                        if (input.requirement != ToolRequirement.NONE) input.tools.forEach {
                            ToolArguments.checkSchema(it.toJson().getJSONObject("function").optJSONObject("parameters"))
                        }
                        return ModelPlan(when {
                            input.requirement == ToolRequirement.NONE || input.tools.isEmpty() -> ToolEnforcement.NONE
                            input.requirement == ToolRequirement.REQUIRED -> ToolEnforcement.HOST_VALIDATED
                            else -> ToolEnforcement.AUTO
                        }, "配对宿主验证所选模型的能力")
                    }
                    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                        negotiate(input)
                        val messages = input.messages.map { message ->
                            message.toJson().apply {
                                if (message.images.isNotEmpty()) {
                                    put("content", message.content)
                                    put("images", JSONArray(message.images.map { JSONObject().put("name", it.name)
                                        .put("mediaType", it.mediaType).put("base64", it.base64) }))
                                }
                                message.toolCalls.firstOrNull()?.let { call ->
                                    continuations[call.id]?.let { put("continuation", JSONObject(it.toString())) }
                                }
                            }
                        }
                        val selectedTools = if (input.requirement == ToolRequirement.NONE) emptyList() else input.tools
                        val inference = JSONObject().put("version", 1).put("role", role.wire).put("messages", JSONArray(messages))
                            .put("tools", JSONArray(selectedTools.map(ToolSpec::toJson)))
                            .put("tool_choice", input.requirement.name.lowercase())
                        val body = JSONObject().put("profile", plugin).put("model", model).put("inference", inference)
                        val streamed = StringBuilder()
                        val result = JSONObject(exchange(body.toString().toByteArray(Charsets.UTF_8), input.cancellation, input.diagnostic) { delta ->
                            input.cancellation.ensureActive()
                            streamed.append(delta)
                            emit(ChatStreamEvent.Content(delta))
                        })
                        input.cancellation.ensureActive()
                        require(result.getInt("version") == 1 && result.getString("model") == model && result.getString("provider") == plugin)
                        val message = result.getJSONObject("message")
                        check(message.getString("role") == "assistant" && message.getString("content") == streamed.toString()) {
                            "电脑模型流与完成回执不一致"
                        }
                        val continuation = message.optJSONObject("continuation")?.let { opaque ->
                            val envelope = readModelContinuation(opaque)
                            if (envelope.binding.provider != plugin || envelope.binding.model != model)
                                throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "配对模型续接身份不匹配")
                            JSONObject(opaque.toString())
                        }
                        val ids = mutableSetOf<String>()
                        val calls = message.optJSONArray("tool_calls")?.let { values ->
                            List(values.length()) { i ->
                                val call = values.getJSONObject(i)
                                val function = call.getJSONObject("function")
                                val id = call.getString("id")
                                require(ids.add(id) && call.getString("type") == "function" && selectedTools.any { it.name == function.getString("name") })
                                ToolCall(id, function.getString("name"), function.getString("arguments"))
                            }
                        }.orEmpty()
                        val finish = result.getString("finish_reason")
                        if (finish !in setOf("stop", "tool_calls")) throw ModelFailure(ModelFailureKind.INCOMPLETE, "配对模型响应未完整结束")
                        validateModelCallEnvelope(calls, selectedTools, input.requirement, input.messages)
                        if (calls.isEmpty() && streamed.isBlank()) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "配对模型未返回内容或工具调用")
                        for ((i, call) in calls.withIndex()) emit(ChatStreamEvent.ToolCallDelta(i, call.id, call.name, call.arguments))
                        emit(ChatStreamEvent.Finished(finish))
                        emit(ChatStreamEvent.Done)
                        input.cancellation.ensureActive()
                        if (continuation != null) for (call in calls) continuations[call.id] = continuation
                    }
                    override fun importContinuation(value: ModelContinuation) {
                        checkOpen()
                        if (value.binding != binding) throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "配对模型续接绑定不匹配")
                        val rows = JSONObject(value.payload).getJSONArray("calls")
                        val imported = linkedMapOf<String, JSONObject>()
                        for (i in 0 until rows.length()) {
                            val row = rows.getJSONObject(i)
                            val id = row.getString("id")
                            val opaque = row.getJSONObject("continuation")
                            val envelope = readModelContinuation(opaque)
                            if (id.isBlank() || imported.containsKey(id) || envelope.binding.provider != plugin || envelope.binding.model != model)
                                throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "配对工具续接信息不匹配")
                            imported[id] = JSONObject(opaque.toString())
                        }
                        continuations.putAll(imported)
                    }
                    override fun exportContinuation(): ModelContinuation? {
                        checkOpen()
                        if (continuations.isEmpty()) return null
                        return ModelContinuation(binding, JSONObject().put("calls", JSONArray(continuations.map { (id, opaque) ->
                            JSONObject().put("id", id).put("continuation", opaque)
                        })).toString())
                    }
                    override fun close() { if (!closed) { closed = true; continuations.clear() } }
                }
            }
        }
}
