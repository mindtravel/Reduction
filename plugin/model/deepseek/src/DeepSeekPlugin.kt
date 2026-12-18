package com.mindtravel.reduction.plugin.model.deepseek

import com.mindtravel.reduction.plugin.model.deepseek.search.DeepSeekSearchApi
import com.mindtravel.reduction.plugin.model.support.CompletionsEndpointGateway
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.plugin.model.support.catalogAccount
import com.mindtravel.reduction.plugin.model.support.validatedCompletionOptions
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.model.AccountTarget
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelAccount
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/**
 * DeepSeek over Chat Completions, with its thinking options and web search.
 */
class DeepSeekPlugin : ModelPlugin {
    override val id = "deepseek"
    override val providers = setOf("deepseek")

    override fun gateway(provider: String, context: PluginContext): ChatGateway {
        val base = ModelPlugins.defaultBase(id)
        val http = context.find(ModelHttp::class.java) ?: ModelHttp(baseUrl = base,
            log = com.mindtravel.reduction.logging.diagnostics.Logs::add)
        return CompletionsEndpointGateway(CompletionsGateway(http), sharedBase = base)
    }

    override fun validateOptions(provider: String, options: ModelPluginOptions) { validatedCompletionOptions(provider, options) }
    override fun search(endpoint: String): SearchGateway = DeepSeekSearchApi(ModelHttp(baseUrl = endpoint))
    // The balance address and fields are catalogue data; this plugin only serves the provider.
    override fun account(target: AccountTarget): ModelAccount? = catalogAccount(target)
}
