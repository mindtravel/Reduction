package com.mindtravel.reduction.runtime.chat

interface ChatCallbacks {
    fun beforeModelRequest() = Unit
    /** The model finished processing this turn's initial input, before any tool exchanges. */
    fun onInitialInputAccepted() = Unit
    /** Called before a tool can commit an effect. False stops the turn before the call. */
    fun beforeToolExecution(): Boolean = true
    fun onToken(text: String)
    /**
     * A step sentence the turn may speak once, before any later step. [summary] is already
     * shown by [onToolStarted]; this is only the voice, and only the first call of a turn is read.
     */
    fun onToolStep(summary: String) = Unit
    /** [summary] is the one line shown for this call. */
    fun onToolStarted(name: String, summary: String, arguments: String)
    /** [handedTo] names the workspace when this call handed work over and it was taken. */
    fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String? = null)
    /** All tool responses for this model round are recorded. A queued turn may now take over. */
    fun yieldAfterTools(): Boolean = false
    fun afterToolBatch(): com.mindtravel.reduction.runtime.lifecycle.loop.ToolBatchControl =
        com.mindtravel.reduction.runtime.lifecycle.loop.ToolBatchControl(shouldYield = yieldAfterTools())
    /** The request did not get through and is being sent again; [attempt] counts from 2. */
    fun onRetrying(attempt: Int, attempts: Int) = Unit
    /** Host-verified card facts for this reply, delivered before completion. */
    fun onReplyCards(cards: List<com.mindtravel.reduction.runtime.api.card.CardLinks.Link>,
                     undos: List<com.mindtravel.reduction.runtime.api.card.CardLinks.Undo> = emptyList()) = Unit
    fun onCompleted(text: String)
    fun onFailed(message: String)
}
