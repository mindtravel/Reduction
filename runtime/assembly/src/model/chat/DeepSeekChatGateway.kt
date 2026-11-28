package com.mindtravel.reduction.model.chat

import com.mindtravel.reduction.model.DeepSeekHttp
import org.json.JSONObject

/** Application adapter retained for callers; the model module owns all provider wire behavior. */
class DeepSeekChatGateway(private val http: DeepSeekHttp, private val parser: ChatStreamParser = ChatStreamParser()) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession =
        DeepSeekModelSession(modelBinding(request), http, request.apiKey, request.pluginOptions, parser)
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}

internal fun chatCompletionOptions(provider: String, options: ModelPluginOptions): JSONObject = validatedCompletionOptions(provider, options)
