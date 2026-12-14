package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.modelBinding
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.model.streamBound

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.http.ModelHttp
import org.json.JSONObject

/** Binds a chat request to a Chat Completions wire session on one endpoint. */
class CompletionsGateway(private val http: ModelHttp, private val parser: ChatStreamParser = ChatStreamParser()) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession =
        CompletionsModelSession(modelBinding(request), http, request.apiKey, request.pluginOptions, parser,
            com.mindtravel.reduction.runtime.model.ModelSelections.capabilities(request.modelPlugin,request.model,request.apiBase))
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}

/**
 * Serves a role's configured Chat Completions endpoint. Requests for [sharedBase] reuse [shared],
 * the host's own client; any other endpoint gets a client of its own.
 */
class CompletionsEndpointGateway(private val shared: ChatGateway? = null,
                                 private val sharedBase: String = "") : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val gateway = if (shared != null && request.apiBase == sharedBase) shared
        else CompletionsGateway(ModelHttp(baseUrl = request.apiBase, optionalKey = true,
            log = com.mindtravel.reduction.logging.diagnostics.Logs::add, headers = sessionHeaders(request)))
        return gateway.openModelSession(request)
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}

/** One routing id per opened model session, for a provider whose catalogue entry asks for it. */
internal fun sessionHeaders(request: ChatRequest): Map<String, String> {
    val provider = runCatching { ModelPlugins.profile(request.modelPlugin)?.provider }.getOrNull()
        ?: runCatching { ModelPlugins.provider(request.modelPlugin) }.getOrNull()
        ?: runCatching { ModelPlugins.custom(request.modelPlugin) }.getOrNull()
    val name = provider?.sessionHeader.orEmpty()
    return if (name.isEmpty()) emptyMap() else mapOf(name to java.util.UUID.randomUUID().toString())
}
