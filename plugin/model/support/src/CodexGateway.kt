package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.modelBinding
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.model.streamBound

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelTransport

/** Routes a Codex request to its Responses transport. */
open class CodexGateway(protected val send: ModelTransport) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val binding = modelBinding(request)
        if (binding.provider != "codex") throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型与已选插件不匹配")
        return CodexModelSession(binding, send, request.pluginOptions)
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}
