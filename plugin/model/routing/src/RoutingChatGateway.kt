package com.mindtravel.reduction.model.routing

import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.chat.model.openModelSession
import com.mindtravel.reduction.runtime.chat.model.streamBound

import com.mindtravel.reduction.model.chat.*

import com.mindtravel.reduction.core.ApiException
import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.model.settings.ModelPlugins
import com.mindtravel.reduction.runtime.diagnostics.DiagnosticSpan

/** Select the role’s model plugin while the caller owns the conversation and tool loop. */
class RoutingChatGateway(adapters: Map<String, ChatGateway>) : ModelSessionGateway {
    private val installed = adapters.toMap()

    override fun openModelSession(request: ChatRequest): ModelSession {
        val selection = ModelPlugins.profile(request.modelPlugin)
            ?: throw ApiException("未知模型插件：" + request.modelPlugin)
        val plugin = installed[selection.provider.adapter] ?: throw ApiException("此设备未安装模型适配器：" + selection.provider.adapter)
        val verify = ModelPlugins.checkBinding(request.modelPlugin)
        verify()
        val session = plugin.openModelSession(request)
        return object : ModelSession by session {
            override fun negotiate(input: ModelInput): ModelPlan { verify(); return session.negotiate(input) }
            override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                val epoch = ModelPlugins.observedPackageEpoch(request.modelPlugin)
                val observed = epoch?.let { com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics.runtime(
                    com.mindtravel.reduction.diagnostics.DiagnosticLog.current, request.modelPlugin, it, "model_adapter_invocation",
                    parent = input.diagnostic, scope = "model_adapter_invocation") }
                try {
                verify()
                var nextCheck = System.nanoTime()
                session.stream(input) { event ->
                    val now = System.nanoTime()
                    if (now >= nextCheck || event is ChatStreamEvent.ToolCallDelta || event is ChatStreamEvent.Done) {
                        verify()
                        nextCheck = now + 100_000_000L
                    }
                    emit(event)
                }
                verify()
                observed?.runtimeReturned("adapter invocation returned", "returned")
                } catch (failure: Throwable) { observed?.runtimeFailed(failure); throw failure }
            }
            override fun importContinuation(value: ModelContinuation) { verify(); session.importContinuation(value) }
        }
    }

    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)

    companion object {
        fun builtIn(
            completions: ChatGateway,
            sendToCodex: ModelTransport? = null,
            streamDot: ModelStreamingTransport? = null,
            sendToDot: ModelTransport
        ) = RoutingChatGateway(buildMap {
            put("completions", ChatCompletionsModelPlugin(completions))
            put("gpt-dot", GptDotModelPlugin(sendToDot, streamDot))
            if (sendToCodex != null) put("codex", CodexModelPlugin(sendToCodex))
        })
    }
}

/** DeepSeek, DSH and direct GPT API use the role's configured Chat Completions endpoint. */
private class ChatCompletionsModelPlugin(private val defaultGateway: ChatGateway) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val gateway = if (request.modelPlugin == "deepseek" &&
            request.apiBase == com.mindtravel.reduction.model.adapters.DeepSeekHttp.DEFAULT_BASE_URL) defaultGateway
        else DeepSeekChatGateway(com.mindtravel.reduction.model.adapters.DeepSeekHttp(baseUrl = request.apiBase, optionalKey = true, log = com.mindtravel.reduction.diagnostics.Logs::add))
        return gateway.openModelSession(request)
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}
