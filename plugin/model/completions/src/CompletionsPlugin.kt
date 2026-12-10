package com.mindtravel.reduction.plugin.model.completions

import com.mindtravel.reduction.plugin.model.support.CompletionsEndpointGateway
import com.mindtravel.reduction.plugin.model.support.validatedCompletionOptions
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelPlugin

/**
 * The neutral OpenAI-compatible Chat Completions adapter. It owns no provider: every catalogue
 * preset and every custom address is served here, so removing a vendor plugin never removes the
 * generic API.
 */
class CompletionsPlugin : ModelPlugin {
    override val id = "completions"
    override val providers = emptySet<String>()
    override val adapters = setOf("completions")

    override fun gateway(provider: String, context: PluginContext): ChatGateway = CompletionsEndpointGateway()
    override fun validateOptions(provider: String, options: ModelPluginOptions) {
        validatedCompletionOptions(provider, options)
    }
}
