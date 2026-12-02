package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime
import com.mindtravel.reduction.runtime.chat.model.fromModelInput
import com.mindtravel.reduction.runtime.chat.model.toModelInput

import com.mindtravel.reduction.runtime.api.TextSanitizer
import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelLoop
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import org.json.JSONArray
import org.json.JSONObject

/** Runs a chat turn with runtime tools, replay, and response callbacks. */
class ChatSession(
    private val gateway: ChatGateway,
    private val unresolvedContext: () -> String = { "" },
    private val replay: TurnReplay? = null,
    private val networkAttempts: Int = ATTEMPTS,
    private val pause: (Long) -> Unit = { Thread.sleep(it) }
) : ChatEngine {
    companion object {
        const val ATTEMPTS = 3
        const val MAX_PICTURES_SHOWN = 8
    }

    override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) = runWithTools(request, tools, callbacks)

    fun runWithTools(request: ChatRequest, tools: HarnessTools, callbacks: ChatCallbacks) {
        val borrowed = request.toolLifetime as? ToolLifetime.Run
        if (borrowed != null) runBound(request, borrowed, tools, callbacks)
        else ToolLifetime.Run().use { run -> runBound(request.copy(toolLifetime = run), run, tools, callbacks) }
    }

    private fun runBound(request: ChatRequest, lifetime: ToolLifetime.Run, tools: HarnessTools, callbacks: ChatCallbacks) {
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
        val port = object : HarnessTools by tools {
            override fun declarations() = tools.declarations()
            override fun presentation(call: ToolCall) = tools.presentation(call)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                val diagnostic = request.diagnostic?.child("model.tool", JSONObject()
                    .put("executionCallId", executionId).put("modelCallId", call.id).put("tool", call.name).put("requestId", requestId))
                diagnostic?.event("model.tool.dispatched", JSONObject().put("round", observedRound)
                    .put("callId", call.id).put("name", call.name).put("arguments", call.arguments))
                val perform = { tools.execute(call, executionId, requestId) }
                val result = trace?.executing(perform) ?: perform()
                diagnostic?.event("model.tool.result", JSONObject().put("round", observedRound).put("callId", call.id)
                    .put("name", call.name).put("text", result.text).put("status", if (result.succeeded) "SUCCEEDED" else "FAILED").put("errorCode", result.errorCode))
                return result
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
            override fun afterToolBatch() = callbacks.afterToolBatch()
            override fun onAwaitingNotification(projects: List<String>) = callbacks.onAwaitingNotification(projects)
            override fun onRetrying(attempt: Int, attempts: Int) = callbacks.onRetrying(attempt, attempts)
            override fun onCompleted(text: String) = callbacks.onCompleted(text)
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
        ModelLoop(lifetime.session(gateway, request), port, hooks, networkAttempts = networkAttempts, pause = pause).run(
            request.copy(tools = tools.declarations()).toModelInput().copy(messages = messages, diagnosticSources = sources))
    }
}

