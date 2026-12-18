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
     * Otherwise [onNotJoined] is called once: with true when the host answered it in a later turn
     * of its own, with false when nothing will; the caller must then run it as its own turn, so an
     * accepted follow-up is never left without a reply.
     */
    fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String,
               images: List<ChatImage> = emptyList(), onNotJoined: (answered: Boolean) -> Unit = {},
               onJoined: () -> Unit = {}): Boolean = false

    fun run(
        request: ChatRequest,
        tools: ToolRegistry,
        callbacks: ChatCallbacks
    )
}
