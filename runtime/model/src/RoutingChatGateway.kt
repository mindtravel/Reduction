package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.http.DeepSeekHttp
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelStreamingTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransport

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan

/**
 * Select the role’s model plugin while the caller owns the conversation and tool loop.
 * [gateways] are keyed by catalogue provider id, or by adapter for providers without a plugin of their own.
 */
class RoutingChatGateway(gateways: Map<String, ChatGateway>) : ModelSessionGateway {
    private val installed = gateways.toMap()

    /** The gateway that serves [profile], for diagnostics that record which code handled a request. */
    fun gatewayFor(profile: String): ChatGateway? = runCatching { ModelPlugins.profile(profile) }.getOrNull()
        ?.let { installed[it.provider.id] ?: installed[it.provider.adapter] }

    override fun openModelSession(request: ChatRequest): ModelSession {
        val selection = ModelPlugins.profile(request.modelPlugin)
            ?: throw ApiException("未知模型插件：" + request.modelPlugin)
        val plugin = installed[selection.provider.id] ?: installed[selection.provider.adapter] ?: throw ApiException("此设备未安装模型适配器：" + selection.provider.adapter)
        val verify = ModelPlugins.checkBinding(request.modelPlugin)
        verify()
        val session = plugin.openModelSession(request)
        return object : ModelSession by session {
            override fun negotiate(input: ModelInput): ModelPlan { verify(); return session.negotiate(input) }
            override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                val epoch = ModelPlugins.observedPackageEpoch(request.modelPlugin)
                val observed = epoch?.let { com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics.runtime(
                    com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current, request.modelPlugin, it, "model_adapter_invocation",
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
        /** Routes among [plugins], handing each the host's shared [http] client and [transports]. */
        fun installed(plugins: List<ModelPlugin>, transports: ModelTransports = ModelTransports(), http: DeepSeekHttp? = null): RoutingChatGateway {
            val services = buildMap<Class<*>, Any> {
                put(ModelTransports::class.java, transports)
                if (http != null) put(DeepSeekHttp::class.java, http)
            }
            val context = PluginContext(CancelSignal(), services)
            return RoutingChatGateway(buildMap {
                for (plugin in plugins) {
                    for (provider in plugin.providers) plugin.gateway(provider, context)?.let { put(provider, it) }
                    for (adapter in plugin.adapters) if (adapter !in this) plugin.gateway(adapter, context)?.let { put(adapter, it) }
                }
            })
        }

        /** The same, over every model plugin on this class's classpath. */
        fun installed(
            http: DeepSeekHttp? = null,
            sendToCodex: ModelTransport? = null,
            streamDot: ModelStreamingTransport? = null,
            sendToDot: ModelTransport? = null,
        ) = installed(PluginHost.of(RoutingChatGateway::class.java.classLoader).all(ModelPlugin::class.java),
            ModelTransports(sendToCodex, streamDot, sendToDot), http)
    }
}
