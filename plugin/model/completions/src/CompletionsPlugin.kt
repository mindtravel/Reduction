package com.mindtravel.reduction.plugin.model.completions

import com.mindtravel.reduction.plugin.model.support.CompletionsEndpointGateway
import com.mindtravel.reduction.plugin.model.support.catalogAccount
import com.mindtravel.reduction.plugin.model.support.ProbeHttp
import com.mindtravel.reduction.plugin.model.support.listedProtocols
import com.mindtravel.reduction.plugin.model.support.probeSpeak
import com.mindtravel.reduction.plugin.model.support.protocolName
import com.mindtravel.reduction.plugin.model.support.validatedCompletionOptions
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.model.AccountTarget
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.EndpointAnswer
import com.mindtravel.reduction.runtime.model.EndpointProbe
import com.mindtravel.reduction.runtime.model.EndpointTarget
import com.mindtravel.reduction.runtime.model.ModelAccount
import com.mindtravel.reduction.runtime.model.ModelPlugin
import org.json.JSONArray
import org.json.JSONObject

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
    override fun probe(adapter: String): EndpointProbe = CompletionsProbe
    // A catalogue row may declare how its provider reports a balance; the read itself is shared data-driven code.
    override fun account(target: AccountTarget): ModelAccount? = catalogAccount(target)
}

/** Recognises an address that answers Chat Completions requests carrying a bearer key. */
object CompletionsProbe : EndpointProbe {
    override val label = "Chat Completions"

    private fun http(target: EndpointTarget) = ProbeHttp(target,
        if (target.key.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer " + target.key))

    override fun listed(target: EndpointTarget): List<String> =
        http(target).get("/models").takeIf { it.ok }?.let { listedProtocols(it.json, target.model) }.orEmpty()

    override fun names(protocol: String) = protocolName(protocol) in NAMES

    override fun speak(target: EndpointTarget): EndpointAnswer {
        fun body(limit: String) = JSONObject().put("model", target.model).put(limit, 1)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
        return probeSpeak(http(target), target, "/chat/completions", body("max_tokens"),
            // Some models take the output limit only under its newer name, and say so in the refusal.
            alternative = { reply -> if (reply.status == 400 && NEWER_LIMIT in reply.body) body(NEWER_LIMIT) else null }
        ) { it.optJSONArray("choices") != null }
    }

    private const val NEWER_LIMIT = "max_completion_tokens"
    private val NAMES = setOf("completions", "chat-completions", "chat/completions", "chat", "openai",
        "openai-completions", "openai-chat", "openai-compatible")
}
