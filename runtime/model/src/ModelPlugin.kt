package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.loading.plugin.ModelPlugin as PluginModelContract
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/**
 * One model vendor: `plugin/model/<id>`. It names the catalogue providers it serves and opens
 * their sessions; the wire protocols it speaks are shared code in `plugin/model/support`.
 */
interface ModelPlugin : PluginModelContract {
    /** Provider ids from the model catalogue that this vendor serves. */
    val providers: Set<String>

    override val capabilities: Set<String> get() = providers

    /** Catalogue adapters this vendor also serves for installed providers that have no plugin of their own. */
    val adapters: Set<String> get() = emptySet()

    /** The gateway for [provider] (or adapter), or null when this host lacks the connection it needs. */
    fun gateway(provider: String, context: PluginContext): ChatGateway?

    /** Rejects role options this vendor would refuse, before any request is sent. */
    fun validateOptions(provider: String, options: ModelPluginOptions) {}

    /** Instructions this vendor's requests always carry, which a relaying host verifies. */
    val hostInstructions: String? get() = null

    /** This vendor's web search at [endpoint], when it offers one. */
    fun search(endpoint: String): SearchGateway? = null

    /** How [adapter] recognises a custom address that speaks its protocol; null when it cannot tell. */
    fun probe(adapter: String): EndpointProbe? = null

    /**
     * The balance or plan behind [target], read without spending inference; null when this plugin
     * cannot tell. A read that fails returns null rather than throwing.
     */
    fun account(target: AccountTarget): ModelAccount? = null
}

/** The host's connections to model services that are reached through it. Offered to plugins as a service. */
class ModelTransports
