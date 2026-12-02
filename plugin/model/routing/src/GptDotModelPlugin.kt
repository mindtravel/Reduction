package com.mindtravel.reduction.model.routing

import com.mindtravel.reduction.model.adapters.chat.GptDotModelSession
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime
import com.mindtravel.reduction.runtime.chat.model.modelBinding
import com.mindtravel.reduction.runtime.chat.model.openModelSession

import com.mindtravel.reduction.model.chat.*

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.runtime.diagnostics.DiagnosticSpan

internal class GptDotModelPlugin(send: ModelTransport,
    private val streamResponse: ModelStreamingTransport? = null
) : CodexModelPlugin(send) {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val binding = modelBinding(request)
        if (binding.provider != "gpt-dot") throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型与已选插件不匹配")
        return GptDotModelSession(binding, send, request.pluginOptions, streamResponse, request.toolLifetime is ToolLifetime.Run)
    }
}
