package com.mindtravel.reduction.model.chat

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.diagnostics.DiagnosticContext

internal class GptDotModelPlugin(send: ResponsesTransport,
    private val streamResponse: ((ByteArray, CancelSignal, DiagnosticContext?, (String) -> Unit) -> String)? = null
) : CodexModelPlugin(send) {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val binding = modelBinding(request)
        if (binding.provider != "gpt-dot") throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型与已选插件不匹配")
        return GptDotModelSession(binding, send, request.pluginOptions, streamResponse, request.toolLifetime is ToolLifetime.Run)
    }
}
