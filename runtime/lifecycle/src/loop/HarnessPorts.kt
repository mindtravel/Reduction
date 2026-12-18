package com.mindtravel.reduction.runtime.lifecycle.loop

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import org.json.JSONArray

data class ToolPresentation(val summary: String)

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
    /** Set by the owner of the delivery contract, independent of the system message. */
    val delivery: HarnessPolicy get() = HarnessPolicy.Default
    fun declarations(): List<ToolSpec>
    /** Called only after the entire response passed protocol validation. No dispatch here. */
    fun prepare(calls: List<ToolCall>) = Unit
    fun presentation(call: ToolCall): ToolPresentation = ToolPresentation(call.name)
    fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult
    /** Whether repeating this exact call is safe when its durable result was not recorded. */
    fun repeatable(call: ToolCall): Boolean = false
    /** Releases resources owned by this turn after the model loop stops. */
    fun release() = Unit
}

/** A role supplies semantic policy, never a second inference loop or message history. */
interface HarnessPolicy {
    object Default : HarnessPolicy
    val requirement: ToolRequirement get() = ToolRequirement.AUTO
    val correctionLimit: Int get() = 0
    val propagateFailures: Boolean get() = false
    fun acceptEmptyCompletion(): Boolean = false
    fun correction(failure: Exception): String? = null
    fun onCorrection(failure: Exception) = Unit
}

/** The one correction every role gives a model that called a tool this request did not declare. */
object UndeclaredToolCorrection {
    /** How often one turn may be told so before it fails. */
    const val LIMIT = 2

    fun instruction(failure: Exception): String? = (failure as? ModelFailure)?.undeclaredTool?.let { name ->
        "错误：工具 $name 在这一轮不存在，没有执行。请只调用这一轮声明的工具重新完成这一步。"
    }
}

/** Retry only the current inference before any visible output, never an executed tool batch. */
interface HarnessRetryPolicy {
    val maximumAttempts: Int
    fun delay(failure: Exception, failedAttempt: Int): Long?
    fun exhausted(failure: Exception): Exception = failure
}

data class ToolBatchControl(val shouldYield: Boolean = false, val instruction: String? = null)

/** Host observations are injected; the loop knows no UI, settings, ledger or provider. */
interface HarnessHooks {
    /** Optional durable session snapshot for the next step; null keeps the loop's current history. */
    fun beforeStep(): List<ChatMessage>? = null
    /** Source indices for a replaced step snapshot; null clears stale indices after replacement. */
    fun diagnosticSourcesForStep(messages: List<ChatMessage>): JSONArray? = null
    /** Called before a validated message is exposed to later steps or tool execution. */
    fun messageAppended(message: ChatMessage, kind: String, id: String, callId: String? = null) = Unit
    fun beforeModelRequest() = Unit
    fun onInitialInputAccepted() = Unit
    fun beforeToolExecution(): Boolean = true
    fun onToken(text: String) = Unit
    fun onToolStarted(call: ToolCall, presentation: ToolPresentation) = Unit
    fun onToolFinished(call: ToolCall, durationMs: Long, result: HarnessToolResult) = Unit
    fun yieldAfterTools(): Boolean = false
    fun afterToolBatch(): ToolBatchControl = ToolBatchControl(shouldYield = yieldAfterTools())
    fun onRetrying(attempt: Int, attempts: Int) = Unit
    fun onCompleted(text: String) = Unit
    fun onFailed(message: String) = Unit
    fun request(round: Int, attempt: Int, input: ModelInput) = Unit
    fun event(type: String, round: Int, data: JSONObject) = Unit
    fun source(index: Int, message: ChatMessage, kind: String, id: String, callId: String? = null): JSONObject? = null
    fun firstContent(text: String): String = text
}
