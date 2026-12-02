package com.mindtravel.reduction.model.routing

import com.mindtravel.reduction.model.adapters.chat.CodexModelSession
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.chat.model.modelBinding
import com.mindtravel.reduction.runtime.chat.model.openModelSession
import com.mindtravel.reduction.runtime.chat.model.streamBound

import com.mindtravel.reduction.model.chat.*

/** Routes a Codex request to its Responses transport. */
internal open class CodexModelPlugin(protected val send: ModelTransport) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val binding = modelBinding(request)
        if (binding.provider != "codex") throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型与已选插件不匹配")
        return CodexModelSession(binding, send, request.pluginOptions)
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}
