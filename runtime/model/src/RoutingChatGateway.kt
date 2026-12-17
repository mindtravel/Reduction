package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelSession

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.settings.ModelEndpoint
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins

/**
 * Select the role’s model plugin while the caller owns the conversation and tool loop.
 * [gateways] are keyed by catalogue provider id, or by adapter for providers without a plugin of their own.
 */
class RoutingChatGateway(gateways: Map<String, ChatGateway>) : ModelSessionGateway {
    private val installed = gateways.toMap()

    /** The gateway that serves [profile], for diagnostics that record which code handled a request. */
    fun gatewayFor(profile: String, endpoint: ModelEndpoint = ModelEndpoint()): ChatGateway? =
        runCatching { ModelPlugins.profile(profile) }.getOrNull()
            ?.provider?.let { provider -> installed[provider.id] ?: installed[provider.adapter] }
            ?: ModelPlugins.custom(profile, endpoint)?.let { provider -> installed[provider.id] ?: installed[provider.adapter] }

    override fun openModelSession(request: ChatRequest): ModelSession {
        val selection = ModelPlugins.profile(request.modelPlugin)
            ?: ModelPlugins.custom(request.modelPlugin, request.endpoint)?.let {
                ModelPlugins.Profile(request.modelPlugin, it, null)
            }
            ?: throw ApiException("未知模型插件：" + request.modelPlugin)
        val plugin = installed[selection.provider.id] ?: installed[selection.provider.adapter]
            ?: throw ApiException("此设备未安装模型适配器：" + selection.provider.adapter)
        return plugin.openModelSession(request)
    }

    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)

    companion object {
        /** Routes among [plugins], handing each the host's shared [http] client and [transports]. */
        fun installed(plugins: List<ModelPlugin>, transports: ModelTransports = ModelTransports(), http: ModelHttp? = null): RoutingChatGateway {
            val services = buildMap<Class<*>, Any> {
                put(ModelTransports::class.java, transports)
                if (http != null) put(ModelHttp::class.java, http)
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
            http: ModelHttp? = null,
        ) = installed(PluginHost.shared().all(ModelPlugin::class.java),
            ModelTransports(), http)
    }
}
