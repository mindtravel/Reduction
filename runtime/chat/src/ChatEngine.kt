package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin

interface ChatEngine {
    /** A saved follow-up arrives while the previous reply is still running; true means it joined that turn. */
    fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String,
               images: List<ChatImage> = emptyList()): Boolean = false

    fun run(
        request: ChatRequest,
        tools: ToolRegistry,
        callbacks: ChatCallbacks
    )
}
