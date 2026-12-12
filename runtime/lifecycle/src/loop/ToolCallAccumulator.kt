package com.mindtravel.reduction.runtime.lifecycle.loop

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ModelToolLimits
import java.util.TreeMap

/** Accumulates one response; observe its terminal event before dispatching the calls. */
class ToolCallAccumulator {
    private data class Partial(var id: String? = null, var name: String? = null, val arguments: StringBuilder = StringBuilder())
    private val partials = TreeMap<Int, Partial>()
    private var argumentSize = 0L
    fun apply(event: ChatStreamEvent.ToolCallDelta) {
        if (event.index !in 0 until ModelToolLimits.MAX_CALLS) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型同轮工具调用过多")
        val partial = partials.getOrPut(event.index) { Partial() }
        event.id?.let {
            if (partial.id != null && partial.id != it) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用 ID 在流中发生变化")
            partial.id = it
        }
        event.name?.let {
            if (partial.name != null && partial.name != it) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具名称在流中发生变化")
            partial.name = it
        }
        argumentSize += event.arguments.orEmpty().length
        if (argumentSize > ModelToolLimits.MAX_ARGUMENT_CHARS) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具参数超过 64000 字")
        partial.arguments.append(event.arguments.orEmpty())
    }
    fun build(): List<ToolCall> {
        val used = mutableSetOf<String>()
        return partials.values.map { partial ->
            val id = partial.id?.takeIf(String::isNotBlank) ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用缺少 ID")
            if (!used.add(id)) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型返回重复的工具调用 ID")
            val name = partial.name?.takeIf(String::isNotBlank) ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用缺少名称")
            ToolCall(id, name, partial.arguments.toString().ifBlank { "{}" })
        }
    }
}
