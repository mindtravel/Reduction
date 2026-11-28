package com.mindtravel.reduction.model.chat

/** Role resolution belongs to application assembly; Responses encoding belongs to model. */
internal open class CodexModelPlugin(protected val send: ResponsesTransport) : ModelSessionGateway {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val binding = modelBinding(request)
        if (binding.provider != "codex") throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型与已选插件不匹配")
        return CodexModelSession(binding, send, request.pluginOptions)
    }
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = streamBound(request, onEvent)
}
