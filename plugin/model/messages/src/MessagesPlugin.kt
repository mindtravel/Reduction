package com.mindtravel.reduction.plugin.model.messages

import com.mindtravel.reduction.plugin.model.support.endpointHeaders
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.model.ModelSelections
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.modelBinding
import com.mindtravel.reduction.runtime.model.streamBound

/**
 * The neutral Messages-protocol adapter. Like the Chat Completions adapter it owns no provider:
 * a custom entry whose saved protocol is `messages` is served here, whoever hosts the endpoint.
 */
class MessagesPlugin : ModelPlugin {
    override val id = "messages"
    override val providers = emptySet<String>()
    override val adapters = setOf("messages")

    override fun gateway(provider: String, context: PluginContext): ChatGateway = MessagesEndpointGateway()
    override fun validateOptions(provider: String, options: ModelPluginOptions) {
        validatedMessagesOptions(provider, options)
    }
}

/** Serves a role's configured Messages endpoint; every opened session gets a client of its own. */
class MessagesEndpointGateway : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        // A saved header may name another protocol version; the key always travels in the key header.
        val http = ModelHttp(baseUrl = request.apiBase, optionalKey = true,
            log = com.mindtravel.reduction.logging.diagnostics.Logs::add,
            headers = mapOf(VERSION_HEADER to PROTOCOL_VERSION) + endpointHeaders(request),
            keyHeader = "x-api-key", endOfStream = ::endsMessageStream)
        return MessagesModelSession(modelBinding(request), http, request.apiKey, request.pluginOptions,
            ModelSelections.capabilities(request.modelPlugin, request.model, request.apiBase))
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)

    companion object {
        const val VERSION_HEADER = "anthropic-version"
        /** The version every host of this protocol accepts; it still takes the request shape sent here. */
        const val PROTOCOL_VERSION = "2023-06-01"
    }
}
