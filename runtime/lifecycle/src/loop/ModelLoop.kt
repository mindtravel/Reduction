package com.mindtravel.reduction.harness.loop

import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.model.chat.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Borrows a bound model session. Its owner closes it after all pages and final replies. */
class ModelLoop(
    private val session: ModelSession,
    private val tools: HarnessTools,
    private val hooks: HarnessHooks = object : HarnessHooks {},
    private val budget: ToolRoundBudget? = null,
    private val networkAttempts: Int = 3,
    private val pause: (Long) -> Unit = { Thread.sleep(it) }
) {
    init { require(networkAttempts > 0) }

    fun run(input: ModelInput) {
        val action = { runRounds(input) }
        if (budget == null) action() else budget.runSession(action)
    }

    private fun runRounds(input: ModelInput) {
        val cancellation = input.cancellation
        cancellation.ensureActive()
        val messages = input.messages.toMutableList()
        val sources = JSONArray(input.diagnosticSources.toString())
        fun append(message: ChatMessage, kind: String, id: String, callId: String? = null) {
            messages += message
            hooks.source(messages.lastIndex, message, kind, id, callId)?.let(sources::put)
        }
        var round = 0
        while (budget?.remaining != 0) {
            cancellation.ensureActive()
            round++
            var attempt = 1
            var requestId = ""
            var visible = false
            val presented = StringBuilder()
            var response: ModelResponse
            while (true) {
                cancellation.ensureActive()
                requestId = UUID.randomUUID().toString()
                val outgoing = input.copy(messages = messages.toList(), tools = if (input.requirement == ToolRequirement.NONE) emptyList() else tools.declarations(),
                    diagnosticSources = JSONArray(sources.toString()), diagnosticRequestId = requestId)
                hooks.beforeModelRequest()
                hooks.request(round, attempt, outgoing)
                try {
                    response = ModelResponseCollector.collect(session, outgoing) { chunk ->
                        val text = if (visible) chunk else hooks.firstContent(chunk)
                        if (text.isNotBlank()) { visible = true; presented.append(text); hooks.onToken(text) }
                    }
                    break
                } catch (failure: NetworkException) {
                    cancellation.ensureActive()
                    hooks.event("network_error", round, JSONObject().put("attempt", attempt).put("message", failure.message).put("partial", presented.toString()))
                    if (visible || attempt >= networkAttempts) throw failure
                    attempt++
                    hooks.onRetrying(attempt, networkAttempts)
                    var remaining = 1200L
                    while (remaining > 0) {
                        cancellation.ensureActive()
                        val slice = minOf(100L, remaining)
                        pause(slice); remaining -= slice
                    }
                } catch (failure: ModelFailure) {
                    hooks.event("invalid_model_output", round, JSONObject().put("kind", failure.kind.name).put("message", failure.message))
                    if (failure.kind in setOf(ModelFailureKind.INVALID_OUTPUT, ModelFailureKind.MISSING_REQUIRED_TOOL)) { hooks.onFailed(failure.message.orEmpty()); return }
                    throw failure
                } catch (failure: Exception) {
                    hooks.event("gateway_error", round, JSONObject().put("attempt", attempt).put("message", failure.message).put("partial", presented.toString()))
                    throw failure
                }
            }
            cancellation.ensureActive()
            hooks.event("response", round, JSONObject().put("content", presented.toString()).put("finishReason", response.finishReason)
                .put("calls", JSONArray(response.calls.map(ToolCall::toJson))))
            if (round == 1 && (response.calls.isNotEmpty() || presented.isNotBlank())) hooks.onInitialInputAccepted()
            if (response.calls.isEmpty()) {
                if (presented.isBlank()) hooks.onFailed("模型没有返回内容") else hooks.onCompleted(presented.toString())
                return
            }
            append(ChatMessage(Role.ASSISTANT, presented.toString().takeIf(String::isNotBlank), response.calls), "model_response", requestId)
            val shown = mutableListOf<ChatImage>()
            val notifications = linkedSetOf<String>()
            for ((index, call) in response.calls.withIndex()) {
                cancellation.ensureActive()
                if (!hooks.beforeToolExecution()) { hooks.onFailed("无法保存工具执行状态，已停止这次处理"); return }
                val presentation = tools.presentation(call)
                hooks.onToolStarted(call, presentation)
                cancellation.ensureActive()
                val started = System.nanoTime()
                val executionId = UUID.randomUUID().toString()
                if (index == 0) check(budget?.trySpendRound() != false) { "The tool round budget is exhausted" }
                val result = tools.execute(call, executionId, requestId)
                cancellation.ensureActive()
                hooks.event("tool_result", round, JSONObject().put("callId", call.id).put("name", call.name).put("result", result.text))
                hooks.onToolFinished(call, (System.nanoTime() - started) / 1_000_000, result)
                append(ChatMessage(Role.TOOL, result.text, toolCallId = call.id), "tool_result", executionId, call.id)
                shown += result.pictures
                result.notificationProject?.let(notifications::add)
            }
            if (shown.isNotEmpty()) append(ChatMessage(Role.USER,
                "［程序补充，不是用户说的话］上面工具结果提到的画面，按顺序是：" + shown.joinToString("、") { it.name },
                images = shown.take(8)), "tool_picture_assembly", "$requestId/pictures")
            if (notifications.isNotEmpty()) {
                hooks.event("awaiting_notification", round, JSONObject())
                hooks.onAwaitingNotification(notifications.toList()); return
            }
            if (hooks.yieldAfterTools()) return
        }
        cancellation.ensureActive()
        val exhausted = checkNotNull(budget)
        val message = "工具调用已达上限 ${exhausted.limit} 轮"
        hooks.onToolLimit(message, if (!exhausted.offerFinalReply()) null else input.copy(messages = messages,
            tools = emptyList(), requirement = ToolRequirement.NONE, diagnosticSources = JSONArray(sources.toString())))
    }
}
