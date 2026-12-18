package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import org.json.JSONObject
import java.util.concurrent.CompletionStage

/** Actual turn events, delivered on the workspace control executor. */
interface NativeSessionListener {
    fun running(sessionId: String) {}
    fun inputsRead(sessionId: String, messageIds: List<String>) {}
    fun personalInput(sessionId: String, at: String) {}
    fun idle(sessionId: String, cancelled: Boolean) {}
    fun error(sessionId: String, failure: Throwable) {}
    fun output(sessionId: String, text: String) {}
}

/**
 * The last turn of a session whose model does the whole task with its own tools. [completed] means
 * the turn ended normally and [text] is its final message; otherwise the turn failed or gave nothing.
 */
data class WholeTaskTurn(val completed: Boolean, val text: String)

/** Session services required by the ported Executor; no Ticket lifecycle decisions. */
interface WorkerSessions {
    fun ensure(info: SessionInfo): CompletionStage<Unit>
    fun prompt(sessionId: String, requestId: String, text: String, mode: DeliveryMode,
               authorize: () -> Unit = {}, accepted: () -> Unit = {}): CompletionStage<Unit>
    fun holds(sessionId: String, requestId: String): CompletionStage<Boolean>
    fun promptedId(requestId: String): String
    fun removePending(sessionId: String, messageId: String): CompletionStage<Unit>
    fun exists(sessionId: String): Boolean
    fun running(sessionId: String): Boolean
    fun cancel(sessionId: String, keepInbox: Boolean = true)
    fun whenIdle(sessionId: String): CompletionStage<Unit>
    fun lastAssistantText(sessionId: String): String
    /** How the last turn of a session whose model runs the whole task ended; null for every other session. */
    fun wholeTaskTurn(sessionId: String): WholeTaskTurn? = null
    fun resume(sessionId: String): CompletionStage<Unit>
    /** Close the role session and any retained resource before the binding is discarded. */
    fun release(sessionId: String): CompletionStage<Unit> = java.util.concurrent.CompletableFuture.completedFuture(Unit)
    fun subscribe(listener: NativeSessionListener): AutoCloseable
}

/** Only these ports adapt the role model, tools, prompt and diagnostics to Reduction. */
interface NativeSessionsHost {
    fun openModel(info: SessionInfo): ModelSession
    /** Role-configured model for background picture summaries; null when the host does not supply one. */
    fun pictureModel(info: SessionInfo): ModelSession? = null
    fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools
    fun systemPrompt(info: SessionInfo): String
    fun checkActive(info: SessionInfo)
    /** Model-facing failure detail. A native host may supply its existing credential-redacted summary. */
    fun failureDetail(info: SessionInfo, failure: Throwable): String = failure.javaClass.simpleName
    /** Read an independently committed tool receipt; null means the outcome remains unknown. Never re-execute. */
    fun recoverToolResult(info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? = null
    /** Receives actual input/response/tool observations; credentials never enter these values. */
    fun observe(info: SessionInfo, type: String, data: JSONObject) {}
    fun modelRequest(info: SessionInfo, input: ModelInput) {}
    /** Runs the summary model for this session; null keeps the plain recent-turns cut. */
    fun summaryModel(info: SessionInfo): SummaryModel? = null
    /** User-visible card storage for session summaries; null keeps summaries out of the card library. */
    fun summaryCards(info: SessionInfo): SummaryCardStore? = null
    /** Top-level card folder for session summaries. */
    fun summaryFolder(info: SessionInfo): String = ConversationSummary.FOLDER
    /** Mechanical credential filter applied before a summary is stored or written to its card. */
    fun summaryRedact(info: SessionInfo, text: String): String = text
}

data class SessionToolIntent(val executionId: String, val requestId: String, val call: ToolCall)
