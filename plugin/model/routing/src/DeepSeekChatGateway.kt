package com.mindtravel.reduction.plugin.model.routing

import com.mindtravel.reduction.plugin.model.adapters.chat.ChatStreamParser
import com.mindtravel.reduction.plugin.model.adapters.chat.DeepSeekModelSession
import com.mindtravel.reduction.plugin.model.adapters.chat.validatedCompletionOptions
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.chat.model.modelBinding
import com.mindtravel.reduction.runtime.chat.model.openModelSession
import com.mindtravel.reduction.runtime.chat.model.streamBound

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession

import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp
import org.json.JSONObject

/** Binds a chat request to the DeepSeek wire session. */
class DeepSeekChatGateway(private val http: DeepSeekHttp, private val parser: ChatStreamParser = ChatStreamParser()) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession =
        DeepSeekModelSession(modelBinding(request), http, request.apiKey, request.pluginOptions, parser)
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}

internal fun chatCompletionOptions(provider: String, options: ModelPluginOptions): JSONObject = validatedCompletionOptions(provider, options)
