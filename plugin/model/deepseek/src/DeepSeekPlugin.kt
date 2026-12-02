package com.mindtravel.reduction.plugin.model.deepseek

import com.mindtravel.reduction.plugin.model.deepseek.search.DeepSeekSearchApi
import com.mindtravel.reduction.plugin.model.support.CompletionsEndpointGateway
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.plugin.model.support.validatedCompletionOptions
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.http.DeepSeekHttp
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/**
 * DeepSeek over Chat Completions, with its thinking options and web search. It also serves the
 * "dsh" catalogue entry and installed providers that only declare the completions adapter.
 */
class DeepSeekPlugin : ModelPlugin {
    override val id = "deepseek"
    override val providers = setOf("deepseek", "dsh")
    override val adapters = setOf("completions")

    override fun gateway(provider: String, context: PluginContext): ChatGateway {
        if (provider != id) return CompletionsEndpointGateway()
        val http = context.find(DeepSeekHttp::class.java) ?: DeepSeekHttp(log = com.mindtravel.reduction.logging.diagnostics.Logs::add)
        return CompletionsEndpointGateway(CompletionsGateway(http))
    }

    override fun reasoningEfforts(provider: String) = if (provider in providers) setOf("low", "high", "max") else emptySet()
    override fun validateOptions(provider: String, options: ModelPluginOptions) { validatedCompletionOptions(provider, options) }
    override fun search(endpoint: String): SearchGateway = DeepSeekSearchApi(DeepSeekHttp(baseUrl = endpoint))
}
