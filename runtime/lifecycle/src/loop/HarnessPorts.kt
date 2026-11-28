package com.mindtravel.reduction.harness.loop

import com.mindtravel.reduction.model.chat.ChatImage
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ModelInput
import com.mindtravel.reduction.model.chat.ToolCall
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONObject

data class ToolPresentation(val summary: String, val announce: Boolean = false)

data class HarnessToolResult(
    val text: String,
    val succeeded: Boolean,
    val errorCode: String? = null,
    val pictures: List<ChatImage> = emptyList(),
    val notificationProject: String? = null,
    val completion: String? = null,
    val correction: Exception? = null
)

/** The host authorizes and executes tools. The model session never receives this port. */
interface HarnessTools {
    fun declarations(): List<ToolSpec>
    /** Called only after the entire response passed protocol validation. No dispatch here. */
    fun prepare(calls: List<ToolCall>) = Unit
    fun usesRoundBudget(name: String): Boolean = true
    fun presentation(call: ToolCall): ToolPresentation = ToolPresentation(call.name)
    fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult
}

/** A role supplies semantic policy, never a second inference loop or message history. */
interface HarnessPolicy {
    val correctionLimit: Int get() = 0
    val continueAfterToolBudget: Boolean get() = false
    val propagateFailures: Boolean get() = false
    fun correction(failure: Exception): String? = null
    fun onCorrection(failure: Exception) = Unit
}

/** Retry only the current inference before any visible output, never an executed tool batch. */
interface HarnessRetryPolicy {
    val maximumAttempts: Int
    fun delay(failure: Exception, failedAttempt: Int): Long?
    fun exhausted(failure: Exception): Exception = failure
}

/** Host observations are injected; the loop knows no UI, settings, ledger or provider. */
interface HarnessHooks {
    fun beforeModelRequest() = Unit
    fun onInitialInputAccepted() = Unit
    fun beforeToolExecution(): Boolean = true
    fun onToken(text: String) = Unit
    fun onToolStarted(call: ToolCall, presentation: ToolPresentation) = Unit
    fun onToolFinished(call: ToolCall, durationMs: Long, result: HarnessToolResult) = Unit
    fun yieldAfterTools(): Boolean = false
    fun onAwaitingNotification(projects: List<String>) = Unit
    fun onRetrying(attempt: Int, attempts: Int) = Unit
    fun onCompleted(text: String) = Unit
    fun onToolLimit(message: String, finalInput: ModelInput?) = onFailed(message)
    fun onFailed(message: String) = Unit
    fun request(round: Int, attempt: Int, input: ModelInput) = Unit
    fun event(type: String, round: Int, data: JSONObject) = Unit
    fun source(index: Int, message: ChatMessage, kind: String, id: String, callId: String? = null): JSONObject? = null
    fun firstContent(text: String): String = text
}
