package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin

/** A line already said and answered somewhere else: the phone, while it could not reach this host. */
data class SaidLine(val id: String, val role: Role, val text: String, val at: Long)

interface ChatEngine {
    /**
     * A saved follow-up arrives while the previous reply is still running. True means the host
     * accepted it into that running turn so the caller must stop queueing it separately.
     * [onJoined] is called later, only when that turn's reply actually read the follow-up as input.
     * Otherwise [onNotJoined] is called once: with the id of the reply line when the host answered
     * it in a later turn of its own ("" when that line is unknown), with null when nothing will; the
     * caller must then run it as its own turn, so an accepted follow-up is never left without a reply.
     */
    fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String,
               images: List<ChatImage> = emptyList(), onNotJoined: (answeredBy: String?) -> Unit = {},
               onJoined: () -> Unit = {}): Boolean = false

    /** True when the host already stored this saved message and answers it on its own; null when unknown. */
    fun holds(origin: DispatchOrigin): Boolean? = null

    /**
     * Keeps [lines] in this engine's history, in order and once each, without answering them.
     * False when the engine has no history of its own or could not keep them.
     */
    fun remember(lines: List<SaidLine>): Boolean = false

    /** The engine keeps the conversation itself: send it only the new user line, not an assembled context. */
    val keepsContext: Boolean get() = false

    fun run(
        request: ChatRequest,
        tools: ToolRegistry,
        callbacks: ChatCallbacks
    )
}
