package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin

interface ChatEngine {
    /** A saved follow-up can invalidate work before it reaches the front of the reply queue. */
    fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String) = Unit

    fun run(
        request: ChatRequest,
        tools: ToolRegistry,
        callbacks: ChatCallbacks
    )
}
