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

/** Serialized provider-neutral message bodies reused while the same immutable message instance is sent. */
internal class WireMessageCache(private val maxChars: Int = 16 * 1024 * 1024) {
    private class Key(val message: com.mindtravel.reduction.runtime.api.model.ChatMessage) {
        override fun hashCode() = System.identityHashCode(message)
        override fun equals(other: Any?) = other is Key && other.message === message
    }
    private val entries = object : LinkedHashMap<Key, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>?) = false
    }
    private var chars = 0
    @Synchronized fun text(message: com.mindtravel.reduction.runtime.api.model.ChatMessage, encode: () -> String): String {
        entries[Key(message)]?.let { return it }
        val value = encode()
        if (value.length <= maxChars) {
            entries[Key(message)] = value
            chars += value.length
            while (chars > maxChars && entries.isNotEmpty()) {
                val eldest = entries.entries.iterator()
                val first = eldest.next()
                chars -= first.value.length
                eldest.remove()
            }
        }
        return value
    }
}

/** Binds a chat request to a Chat Completions wire session on one endpoint. */
class CompletionsGateway(private val http: ModelHttp, private val parser: ChatStreamParser = ChatStreamParser()) : ModelSessionGateway {
    private val wireMessages = WireMessageCache()
    override fun openModelSession(request: ChatRequest): ModelSession =
        CompletionsModelSession(modelBinding(request), http, request.apiKey, request.pluginOptions, parser,
            com.mindtravel.reduction.runtime.model.ModelSelections.capabilities(request.modelPlugin,request.model,request.apiBase))
            .also { it.wireMessages = wireMessages }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}

/**
 * Serves a role's configured Chat Completions endpoint. Requests for [sharedBase] reuse [shared],
 * the host's own client; any other endpoint gets a client of its own.
 */
class CompletionsEndpointGateway(private val shared: ChatGateway? = null,
                                 private val sharedBase: String = "") : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val headers = endpointHeaders(request)
        // The shared client carries no per-entry headers, so an entry that needs any gets its own.
        val gateway = if (shared != null && request.apiBase == sharedBase && headers.isEmpty()) shared
        else CompletionsGateway(ModelHttp(baseUrl = request.apiBase, optionalKey = true,
            log = com.mindtravel.reduction.logging.diagnostics.Logs::add, headers = headers))
        return gateway.openModelSession(request)
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}

/**
 * The request headers one opened model session sends besides its credential: a custom entry's
 * saved headers, and one routing id when the catalogue row or the custom entry asks for it.
 */
fun endpointHeaders(request: ChatRequest): Map<String, String> {
    val provider = runCatching { ModelPlugins.profile(request.modelPlugin)?.provider }.getOrNull()
        ?: runCatching { ModelPlugins.provider(request.modelPlugin) }.getOrNull()
        ?: runCatching { ModelPlugins.custom(request.modelPlugin, request.endpoint) }.getOrNull()
    val name = provider?.sessionHeader.orEmpty()
    return if (name.isEmpty()) request.endpoint.headers
    else request.endpoint.headers + (name to java.util.UUID.randomUUID().toString())
}
