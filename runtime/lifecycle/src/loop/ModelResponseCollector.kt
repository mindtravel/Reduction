package com.mindtravel.reduction.runtime.lifecycle.loop

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolArguments
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.inspectModelCalls

data class ModelResponse(val content: String, val calls: List<ToolCall>, val finishReason: String?,
                         val invalidCalls: Map<String, ModelFailure> = emptyMap())

/** MA05/MA09: a complete-looking call is not executable until the stream has ended. */
object ModelResponseCollector {
    fun collect(session: ModelSession, input: ModelInput, onContent: (String) -> Unit = {}): ModelResponse {
        val response = collectCompleted(session, input, onContent)
        response.invalidCalls.values.firstOrNull()?.let { throw it }
        if (input.requirement == ToolRequirement.REQUIRED && response.calls.isEmpty())
            throw ModelFailure(ModelFailureKind.MISSING_REQUIRED_TOOL, "模型返回中缺少必需工具调用")
        return response
    }

    /** Preserve a complete ordinary reply for a caller's bounded semantic correction. */
    internal fun collectCompleted(session: ModelSession, input: ModelInput, onContent: (String) -> Unit = {}): ModelResponse {
        input.cancellation.ensureActive()
        val declared = input.tools.associateBy { it.name }
        if (declared.size != input.tools.size) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具名重复")
        if (input.requirement == ToolRequirement.REQUIRED && declared.isEmpty())
            throw ModelFailure(ModelFailureKind.INVALID_INPUT, "必须调用工具时不能省略工具声明")
        input.tools.forEach { ToolArguments.checkSchema(it.toJson().getJSONObject("function").optJSONObject("parameters")) }
        session.negotiate(input)
        val accumulator = ToolCallAccumulator()
        val content = StringBuilder()
        var done = false
        var reason: String? = null
        session.stream(input) { event ->
            input.cancellation.ensureActive()
            if (done) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型在结束事件后继续输出")
            when (event) {
                is ChatStreamEvent.Content -> { content.append(event.text); onContent(event.text) }
                is ChatStreamEvent.ToolCallDelta -> {
                    if (input.requirement == ToolRequirement.NONE || declared.isEmpty())
                        throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "当前对话为零工具模式，模型返回了工具调用。")
                    accumulator.apply(event)
                }
                is ChatStreamEvent.Failure -> throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, event.message)
                is ChatStreamEvent.Finished -> reason = event.reason
                ChatStreamEvent.Done -> done = true
            }
        }
        input.cancellation.ensureActive()
        if (!done || reason !in setOf("stop", "tool_calls"))
            throw ModelFailure(ModelFailureKind.INCOMPLETE, "模型响应未完整结束")
        val calls = accumulator.build()
        val invalid = inspectModelCalls(calls, input.tools, input.requirement, input.messages)
            .associate { it.call.id to it.failure }
        return ModelResponse(content.toString(), calls, reason, invalid)
    }

}
