package com.mindtravel.reduction.plugin.model.routing

import com.mindtravel.reduction.plugin.model.adapters.chat.GptDotModelSession
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime
import com.mindtravel.reduction.runtime.chat.model.modelBinding
import com.mindtravel.reduction.runtime.chat.model.openModelSession

import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelStreamingTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransport

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan

internal class GptDotModelPlugin(send: ModelTransport,
    private val streamResponse: ModelStreamingTransport? = null
) : CodexModelPlugin(send) {
    override fun openModelSession(request: ChatRequest): ModelSession {
        val binding = modelBinding(request)
        if (binding.provider != "gpt-dot") throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型与已选插件不匹配")
        return GptDotModelSession(binding, send, request.pluginOptions, streamResponse, request.toolLifetime is ToolLifetime.Run)
    }
}
