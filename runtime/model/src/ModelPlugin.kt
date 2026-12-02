package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelStreamingTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransport
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.loading.plugin.Plugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind

/**
 * One model vendor: `plugin/model/<id>`. It names the catalogue providers it serves and opens
 * their sessions; the wire protocols it speaks are shared code in `plugin/model/support`.
 */
interface ModelPlugin : Plugin {
    override val kind: PluginKind get() = PluginKind.MODEL

    /** Provider ids from the model catalogue that this vendor serves. */
    val providers: Set<String>

    /** Catalogue adapters this vendor also serves for installed providers that have no plugin of their own. */
    val adapters: Set<String> get() = emptySet()

    /** The gateway for [provider] (or adapter), or null when this host lacks the connection it needs. */
    fun gateway(provider: String, context: PluginContext): ChatGateway?

    /** Reasoning-effort values a role may choose for [provider]. */
    fun reasoningEfforts(provider: String): Set<String> = emptySet()

    /** Rejects role options this vendor would refuse, before any request is sent. */
    fun validateOptions(provider: String, options: ModelPluginOptions) {}

    /** Instructions this vendor's requests always carry, which a relaying host verifies. */
    val hostInstructions: String? get() = null

    /** This vendor's web search at [endpoint], when it offers one. */
    fun search(endpoint: String): SearchGateway? = null
}

/** The host's connections to model services that are reached through it. Offered to plugins as a service. */
class ModelTransports(
    val codex: ModelTransport? = null,
    val dotStream: ModelStreamingTransport? = null,
    val dot: ModelTransport? = null,
)
