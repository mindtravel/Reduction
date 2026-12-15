package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin

interface ChatEngine {
    /**
     * A saved follow-up arrives while the previous reply is still running. True means the host
     * accepted it into that running turn so the caller must stop queueing it separately.
     * [onJoined] is called later, only when that turn's reply actually read the follow-up as input.
     */
    fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String,
               images: List<ChatImage> = emptyList(), onJoined: () -> Unit = {}): Boolean = false

    fun run(
        request: ChatRequest,
        tools: ToolRegistry,
        callbacks: ChatCallbacks
    )
}
