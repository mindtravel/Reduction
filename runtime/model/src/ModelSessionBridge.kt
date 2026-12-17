package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.CanonicalJson
import com.mindtravel.reduction.runtime.api.ApiException
import org.json.JSONObject

/** Opens the runtime session for a configured model request. */
interface ModelSessionGateway : ChatGateway {
    fun openModelSession(request: ChatRequest): ModelSession
}

fun modelBinding(request: ChatRequest): ModelBinding {
    val profile = runCatching { ModelPlugins.profile(request.modelPlugin) }.getOrNull()
    val provider = profile?.provider?.id ?: request.modelPlugin.ifBlank {
        throw ApiException("未选择模型插件：请先在设置中为这个角色选择模型")
    }
    val model = profile?.model ?: request.model
    val configuration = JSONObject().put("profile", request.modelPlugin).put("base", request.apiBase)
        .put("credential", request.apiKey).put("options", request.pluginOptions.fieldsFor(provider))
    // Left out at the defaults so an existing entry keeps the binding its saved continuations carry.
    if (!request.endpoint.isDefault) configuration.put("endpoint", JSONObject().put("protocol", request.endpoint.protocol)
        .put("headers", JSONObject(request.endpoint.headers)).put("sessionHeader", request.endpoint.sessionHeader))
    return ModelBinding(provider, model, CanonicalJson.digest(CanonicalJson.canonical(configuration).toByteArray(Charsets.UTF_8)))
}

fun ChatRequest.toModelInput() = ModelInput(messages, tools, temperature,
    if (requireTool) ToolRequirement.REQUIRED else if (tools.isEmpty()) ToolRequirement.NONE else ToolRequirement.AUTO,
    cancellation, diagnostic, diagnosticSources, diagnosticRequestId)

fun ChatRequest.fromModelInput(input: ModelInput) = copy(messages = input.messages,
    tools = if (input.requirement == ToolRequirement.NONE) emptyList() else input.tools,
    temperature = input.temperature, cancellation = input.cancellation,
    requireTool = input.requirement == ToolRequirement.REQUIRED, diagnostic = input.diagnostic,
    diagnosticSources = input.diagnosticSources, diagnosticRequestId = input.diagnosticRequestId)

/** Adapts streaming gateways to the runtime model session contract. */
fun ChatGateway.openModelSession(request: ChatRequest): ModelSession =
    if (this is ModelSessionGateway) openModelSession(request) else object : ModelSession {
        override val binding = modelBinding(request)
        private val forwarded = ToolLifetime.Run()
        private var closed = false
        private fun checkOpen() { if (closed) throw ModelFailure(ModelFailureKind.CLOSED, "模型会话已关闭") }
        override fun negotiate(input: ModelInput): ModelPlan {
            checkOpen()
            input.cancellation.ensureActive()
            if (input.requirement == ToolRequirement.REQUIRED && input.tools.isEmpty())
                throw ModelFailure(ModelFailureKind.INVALID_INPUT, "必需工具调用没有声明工具")
            return ModelPlan(when {
                input.requirement == ToolRequirement.NONE || input.tools.isEmpty() -> ToolEnforcement.NONE
                input.requirement == ToolRequirement.REQUIRED -> ToolEnforcement.HOST_VALIDATED
                else -> ToolEnforcement.AUTO
            })
        }
        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
            negotiate(input)
            this@openModelSession.stream(request.fromModelInput(input).copy(toolLifetime = forwarded), emit)
        }
        override fun importContinuation(value: ModelContinuation) {
            checkOpen()
            if (value.binding != binding) throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "模型续接绑定不匹配")
            forwarded.importContinuation(value)
        }
        override fun exportContinuation(): ModelContinuation? { checkOpen(); return forwarded.exportContinuation() }
        override fun close() { if (!closed) { closed = true; forwarded.close() } }
    }

/** Legacy direct sampling and new harness use the same model session and wire encoder. */
fun ModelSessionGateway.streamBound(request: ChatRequest, emit: (ChatStreamEvent) -> Unit) {
    val run = request.toolLifetime as? ToolLifetime.Run
    if (run != null) run.session(this, request).stream(request.toModelInput(), emit)
    else openModelSession(request).use { it.stream(request.toModelInput(), emit) }
}
