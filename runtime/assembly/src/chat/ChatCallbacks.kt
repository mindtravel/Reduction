package com.mindtravel.reduction.feature.chat.model

interface ChatCallbacks {
    fun beforeModelRequest() = Unit
    /** The model finished processing this turn's initial input, before any tool exchanges. */
    fun onInitialInputAccepted() = Unit
    /** Called before a tool can commit an effect. False stops the turn before the call. */
    fun beforeToolExecution(): Boolean = true
    fun onToken(text: String)
    /** [summary] is the one line shown for this call; [announce] asks for it to be said aloud too. */
    fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean)
    fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String)
    /** All tool responses for this model round are recorded. A queued turn may now take over. */
    fun yieldAfterTools(): Boolean = false
    /** This tool batch registered a result notification. There is no further model round for this turn. */
    fun onAwaitingNotification(projects: List<String>) = Unit
    /** The request did not get through and is being sent again; [attempt] counts from 2. */
    fun onRetrying(attempt: Int, attempts: Int) = Unit
    fun onCompleted(text: String)
    fun onToolLimit(message: String) = onFailed(message)
    /** All tool receipts are available for a final response with no executable tools. */
    fun onToolLimit(message: String, finalRequest: com.mindtravel.reduction.model.chat.ChatRequest) = onToolLimit(message)
    fun onFailed(message: String)
}
