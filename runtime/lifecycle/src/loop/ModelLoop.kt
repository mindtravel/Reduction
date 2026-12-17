package com.mindtravel.reduction.runtime.lifecycle.loop

import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private fun JSONArray.referencesCopy(): JSONArray = JSONArray().also { copy ->
    for (index in 0 until length()) copy.put(get(index))
}

/** Borrows a bound model session. Its owner closes it after all pages and final replies. */
class ModelLoop(
    private val session: ModelSession,
    private val tools: HarnessTools,
    private val hooks: HarnessHooks = object : HarnessHooks {},
    private val networkAttempts: Int = 3,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val policy: HarnessPolicy = object : HarnessPolicy {},
    private val retry: HarnessRetryPolicy? = null
) {
    init { require(networkAttempts > 0); require(policy.correctionLimit >= 0); require(retry == null || retry.maximumAttempts > 0) }

    companion object {
        /** Invalid-argument calls a model may receive back as tool failures in one turn before it ends. */
        const val INVALID_CALL_RETRIES = 3
    }

    fun run(input: ModelInput): String? = runRounds(input)

    private fun runRounds(input: ModelInput): String? {
        val cancellation = input.cancellation
        cancellation.ensureActive()
        val messages = input.messages.toMutableList()
        var sources = input.diagnosticSources.referencesCopy()
        fun append(message: ChatMessage, kind: String, id: String, callId: String? = null) {
            hooks.messageAppended(message, kind, id, callId)
            messages += message
            hooks.source(messages.lastIndex, message, kind, id, callId)?.let(sources::put)
        }
        var round = 0
        var corrections = 0
        var invalidCalls = 0
        fun correct(failure: Exception): Boolean {
            val instruction = policy.correction(failure)
            if (instruction != null && corrections < policy.correctionLimit) {
                corrections++
                policy.onCorrection(failure)
                append(ChatMessage(Role.USER, instruction), "model_correction", UUID.randomUUID().toString())
                hooks.event("correction", round, JSONObject().put("used", corrections).put("limit", policy.correctionLimit).put("message", failure.message))
                return true
            }
            hooks.onFailed(failure.message.orEmpty())
            if (policy.propagateFailures) throw failure
            return false
        }
        rounds@ while (true) {
            cancellation.ensureActive()
            hooks.beforeStep()?.let { snapshot ->
                messages.clear()
                messages.addAll(snapshot)
                sources = hooks.diagnosticSourcesForStep(snapshot)?.referencesCopy() ?: JSONArray()
            }
            round++
            var attempt = 1
            var requestId = ""
            var visible = false
            val presented = StringBuilder()
            var response: ModelResponse
            while (true) {
                cancellation.ensureActive()
                presented.setLength(0)
                requestId = UUID.randomUUID().toString()
                val declared = if (input.requirement == ToolRequirement.NONE) emptyList() else tools.declarations()
                val outgoing = input.copy(messages = messages.toList(), tools = declared,
                    diagnosticSources = sources.referencesCopy(), diagnosticRequestId = requestId)
                hooks.beforeModelRequest()
                hooks.request(round, attempt, outgoing)
                try {
                    response = ModelResponseCollector.collectCompleted(session, outgoing) { chunk ->
                        val text = if (visible) chunk else hooks.firstContent(chunk)
                        // Whitespace is part of the reply, even when it arrives in its own chunk.
                        presented.append(text)
                        if (visible && text.isNotEmpty()) hooks.onToken(text)
                        else if (text.isNotBlank()) {
                            visible = true
                            // Keep leading indentation without publishing a whitespace-only attempt.
                            hooks.onToken(presented.toString())
                        }
                    }
                    break
                } catch (failure: ModelFailure) {
                    if (failure.completedWithoutOutput && !visible && failure.suppressed.isEmpty() && policy.acceptEmptyCompletion()) {
                        cancellation.ensureActive()
                        hooks.event("model.completed_without_output", round, JSONObject())
                        return null
                    }
                    hooks.event("invalid_model_output", round, JSONObject().put("kind", failure.kind.name).put("message", failure.message))
                    if (failure.kind in setOf(ModelFailureKind.INVALID_OUTPUT, ModelFailureKind.MISSING_REQUIRED_TOOL)) {
                        if (correct(failure)) continue@rounds
                        return null
                    }
                    throw failure
                } catch (failure: Exception) {
                    cancellation.ensureActive()
                    hooks.event(if (failure is NetworkException) "network_error" else "gateway_error", round,
                        JSONObject().put("attempt", attempt).put("message", failure.message).put("partial", presented.toString()))
                    if (visible) throw failure
                    val delay = if (retry != null) { if (attempt < retry.maximumAttempts) retry.delay(failure, attempt) else null }
                        else if (failure is NetworkException && attempt < networkAttempts) 1200L else null
                    if (delay == null) throw (retry?.exhausted(failure) ?: failure)
                    require(delay >= 0)
                    attempt++
                    hooks.onRetrying(attempt, retry?.maximumAttempts ?: networkAttempts)
                    var remaining = delay
                    while (remaining > 0) {
                        cancellation.ensureActive()
                        val slice = minOf(100L, remaining)
                        pause(slice); remaining -= slice
                    }
                }
            }
            cancellation.ensureActive()
            hooks.event("response", round, JSONObject().put("content", presented.toString()).put("finishReason", response.finishReason)
                .put("calls", JSONArray(response.calls.map(ToolCall::toJson))))
            if (round == 1 && (response.calls.isNotEmpty() || presented.isNotBlank())) hooks.onInitialInputAccepted()
            if (response.calls.isEmpty()) {
                if (input.requirement == ToolRequirement.REQUIRED) {
                    if (response.content.isNotEmpty()) append(ChatMessage(Role.ASSISTANT, response.content), "model_response", requestId)
                    if (correct(ModelFailure(ModelFailureKind.MISSING_REQUIRED_TOOL, "模型返回中缺少必需工具调用"))) continue
                    return null
                }
                if (presented.isBlank()) hooks.onFailed("模型没有返回内容") else {
                    hooks.messageAppended(ChatMessage(Role.ASSISTANT, presented.toString()), "model_response", requestId)
                    hooks.onCompleted(presented.toString())
                }
                return presented.toString().takeIf(String::isNotBlank)
            }
            tools.prepare(response.calls.filterNot { it.id in response.invalidCalls })
            append(ChatMessage(Role.ASSISTANT, response.content.takeIf(String::isNotEmpty), response.calls), "model_response", requestId)
            val shown = mutableListOf<ChatImage>()
            val notifications = linkedSetOf<String>()
            var completion: String? = null
            var correction: Exception? = null
            for (call in response.calls) {
                cancellation.ensureActive()
                val invalid = response.invalidCalls[call.id]
                if (invalid != null) {
                    if (invalidCalls >= INVALID_CALL_RETRIES) {
                        if (!correct(invalid)) return null
                        continue@rounds
                    }
                    invalidCalls++
                    val result = HarnessToolResult(invalid.message.orEmpty(), false, "invalid_arguments")
                    hooks.onToolStarted(call, ToolPresentation(call.name))
                    hooks.event("tool_result", round, JSONObject().put("callId", call.id).put("name", call.name)
                        .put("result", result.text).put("invalid", true))
                    hooks.onToolFinished(call, 0L, result)
                    append(ChatMessage(Role.TOOL, result.text, toolCallId = call.id), "tool_result",
                        UUID.randomUUID().toString(), call.id)
                    continue
                }
                if (!hooks.beforeToolExecution()) { hooks.onFailed("无法保存工具执行状态，已停止这次处理"); return null }
                val presentation = tools.presentation(call)
                hooks.onToolStarted(call, presentation)
                cancellation.ensureActive()
                val started = System.nanoTime()
                val executionId = UUID.randomUUID().toString()
                val result = tools.execute(call, executionId, requestId)
                if (result.succeeded) ToolFailures.reset(call.name)
                cancellation.ensureActive()
                hooks.event("tool_result", round, JSONObject().put("callId", call.id).put("name", call.name).put("result", result.text))
                hooks.onToolFinished(call, (System.nanoTime() - started) / 1_000_000, result)
                append(ChatMessage(Role.TOOL, result.text, toolCallId = call.id), "tool_result", executionId, call.id)
                shown += result.pictures
                result.notificationProject?.let(notifications::add)
                result.completion?.let { value ->
                    check(completion == null || completion == value) { "A tool batch produced conflicting terminal results" }
                    completion = value
                }
                result.correction?.let { if (correction == null) correction = it }
            }
            if (shown.isNotEmpty()) append(ChatMessage(Role.USER,
                "［程序补充，不是用户说的话］上面工具结果提到的画面，按顺序是：" + shown.joinToString("、") { it.name },
                images = shown), "tool_picture_assembly", "$requestId/pictures")
            correction?.let { failure ->
                if (!correct(failure)) return null
            }
            if (correction != null) continue
            completion?.let { hooks.onCompleted(it); return it }
            if (notifications.isNotEmpty()) hooks.event("awaiting_notification", round, JSONObject())
            val control = hooks.afterToolBatch()
            cancellation.ensureActive()
            if (control.shouldYield) return null
            control.instruction?.takeIf(String::isNotBlank)?.let {
                append(ChatMessage(Role.USER, it), "host_continuation", UUID.randomUUID().toString())
            }
        }
    }
}
