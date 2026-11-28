package com.mindtravel.reduction.feature.chat.model

import com.mindtravel.reduction.core.TextSanitizer
import com.mindtravel.reduction.core.journal.TurnReplay
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.harness.loop.*
import com.mindtravel.reduction.model.chat.*
import org.json.JSONArray
import org.json.JSONObject

/** Application assembly only: host tools, replay and UI callbacks adapt to the common Harness. */
class ChatSession private constructor(
    private val gateway: ChatGateway,
    private val maxToolRounds: Int?,
    private val unresolvedContext: () -> String,
    private val replay: TurnReplay?,
    private val networkAttempts: Int,
    private val pause: (Long) -> Unit,
    private val toolRoundBudget: ToolRoundBudget?
) : ChatEngine {
    constructor(gateway: ChatGateway, maxToolRounds: Int? = null, unresolvedContext: () -> String = { "" },
                replay: TurnReplay? = null, networkAttempts: Int = ATTEMPTS,
                pause: (Long) -> Unit = { Thread.sleep(it) }) :
        this(gateway, maxToolRounds, unresolvedContext, replay, networkAttempts, pause, null)

    constructor(gateway: ChatGateway, toolRoundBudget: ToolRoundBudget, unresolvedContext: () -> String = { "" },
                replay: TurnReplay? = null, networkAttempts: Int = ATTEMPTS,
                pause: (Long) -> Unit = { Thread.sleep(it) }) :
        this(gateway, null, unresolvedContext, replay, networkAttempts, pause, toolRoundBudget)

    init { require(maxToolRounds == null || maxToolRounds >= 0) { "The tool round limit must be nonnegative" } }

    companion object {
        const val ATTEMPTS = 3
        const val MAX_PICTURES_SHOWN = 8
    }

    override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
        val borrowed = request.toolLifetime as? ToolLifetime.Run
        if (borrowed != null) runBound(request, borrowed, tools, callbacks)
        else ToolLifetime.Run().use { run -> runBound(request.copy(toolLifetime = run), run, tools, callbacks) }
    }

    private fun runBound(request: ChatRequest, lifetime: ToolLifetime.Run, tools: ToolRegistry, callbacks: ChatCallbacks) {
        request.cancellation.ensureActive()
        val trace = replay?.begin(request)
        val messages = request.messages.toMutableList()
        val sources = JSONArray(request.diagnosticSources.toString())
        val pending = unresolvedContext()
        if (pending.isNotEmpty()) {
            val first = messages.indexOfFirst { it.role != Role.SYSTEM }
            val at = if (first < 0) messages.size else first
            messages.add(at, ChatMessage(Role.USER, pending))
            for (i in 0 until sources.length()) sources.getJSONObject(i).let {
                if (it.optInt("messageIndex", -1) >= at) it.put("messageIndex", it.getInt("messageIndex") + 1)
            }
            sources.put(DiagnosticMaterials.source(at, messages[at], "pending_work_snapshot", "pending-work/" + request.turnId))
        }
        var observedRound = 0
        val port = object : HarnessTools {
            override fun declarations() = tools.specs()
            override fun presentation(call: ToolCall) = ToolPresentation(tools.summary(call.name, call.arguments), tools.announces(call.name, call.arguments))
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                val diagnostic = request.diagnostic?.child("model.tool", JSONObject()
                    .put("executionCallId", executionId).put("modelCallId", call.id).put("tool", call.name).put("requestId", requestId))
                diagnostic?.event("model.tool.dispatched", JSONObject().put("round", observedRound)
                    .put("callId", call.id).put("name", call.name).put("arguments", call.arguments))
                val perform = { tools.executeWithOutcome(call.name, call.arguments, call.id, executionId, modelRequestId = requestId) }
                val result = trace?.executing(perform) ?: perform()
                diagnostic?.event("model.tool.result", JSONObject().put("round", observedRound).put("callId", call.id)
                    .put("name", call.name).put("text", result.text).put("status", result.status.name).put("errorCode", result.errorCode))
                val succeeded = result.status == com.mindtravel.reduction.core.tool.ToolExecution.Status.SUCCEEDED
                return HarnessToolResult(result.text, succeeded, result.errorCode, tools.pictures(call.name),
                    if (succeeded && result.awaitingNotification) requireNotNull(result.notificationProject) else null)
            }
        }
        val hooks = object : HarnessHooks {
            override fun beforeModelRequest() = callbacks.beforeModelRequest()
            override fun onInitialInputAccepted() = callbacks.onInitialInputAccepted()
            override fun beforeToolExecution() = callbacks.beforeToolExecution()
            override fun onToken(text: String) = callbacks.onToken(text)
            override fun onToolStarted(call: ToolCall, presentation: ToolPresentation) =
                callbacks.onToolStarted(call.name, presentation.summary, call.arguments, presentation.announce)
            override fun onToolFinished(call: ToolCall, durationMs: Long, result: HarnessToolResult) =
                callbacks.onToolFinished(call.name, durationMs, result.succeeded, result.text)
            override fun yieldAfterTools() = callbacks.yieldAfterTools()
            override fun onAwaitingNotification(projects: List<String>) = callbacks.onAwaitingNotification(projects)
            override fun onRetrying(attempt: Int, attempts: Int) = callbacks.onRetrying(attempt, attempts)
            override fun onCompleted(text: String) = callbacks.onCompleted(text)
            override fun onToolLimit(message: String, finalInput: ModelInput?) {
                if (finalInput == null) callbacks.onToolLimit(message)
                else callbacks.onToolLimit(message, request.fromModelInput(finalInput))
            }
            override fun onFailed(message: String) = callbacks.onFailed(message)
            override fun request(round: Int, attempt: Int, input: ModelInput) {
                observedRound = round
                trace?.request(round, attempt, request.fromModelInput(input))
            }
            override fun event(type: String, round: Int, data: JSONObject) { trace?.event(type, round, data) }
            override fun source(index: Int, message: ChatMessage, kind: String, id: String, callId: String?) =
                DiagnosticMaterials.source(index, message, kind, id).apply { callId?.let { put("modelCallId", it) } }
            override fun firstContent(text: String) = TextSanitizer.stripLeadingNullChunks(text)
        }
        val budget = toolRoundBudget ?: maxToolRounds?.let(::ToolRoundBudget)
        ModelLoop(lifetime.session(gateway, request), port, hooks, budget, networkAttempts, pause).run(
            request.copy(tools = tools.specs()).toModelInput().copy(messages = messages, diagnosticSources = sources))
    }
}

