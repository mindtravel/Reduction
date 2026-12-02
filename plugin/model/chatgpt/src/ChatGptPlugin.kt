package com.mindtravel.reduction.plugin.model.chatgpt

import com.mindtravel.reduction.plugin.model.support.CodexGateway
import com.mindtravel.reduction.plugin.model.support.CompletionsEndpointGateway
import com.mindtravel.reduction.plugin.model.support.validatedCompletionOptions
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.model.ModelTransports
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/** GPT: the direct API over Chat Completions, and the hosted models reached through Codex over Responses. */
class ChatGptPlugin : ModelPlugin {
    override val id = "chatgpt"
    override val providers = setOf("chatgpt", "codex")

    override fun gateway(provider: String, context: PluginContext): ChatGateway? =
        if (provider == "codex") context.find(ModelTransports::class.java)?.codex?.let(::CodexGateway)
        else CompletionsEndpointGateway()

    override fun validateOptions(provider: String, options: ModelPluginOptions) {
        if (provider == "chatgpt") validatedCompletionOptions(provider, options)
    }
}
