package com.mindtravel.reduction.plugin.model.adapters.chat

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelToolLimits
import com.mindtravel.reduction.runtime.api.model.ToolArguments
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.validateModelCalls

import java.util.concurrent.locks.ReentrantLock
import org.json.JSONObject

/** Shared lifecycle mechanics; provider state is owned exclusively by the concrete session. */
abstract class BoundModelSession(final override val binding: ModelBinding) : ModelSession {
    private val lock = ReentrantLock()
    private val busy = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var closing = false
    @Volatile private var closed = false
    @Volatile private var cancellation: com.mindtravel.reduction.runtime.api.CancelSignal? = null

    protected fun requireOpen() {
        if (closing || closed) throw ModelFailure(ModelFailureKind.CLOSED, "模型会话已关闭或正在关闭")
    }
    protected fun validate(input: ModelInput) {
        requireOpen()
        input.cancellation.ensureActive()
        if (input.messages.isEmpty() || !input.temperature.isFinite() || input.temperature !in 0.0..2.0 ||
            input.tools.map { it.name }.distinct().size != input.tools.size ||
            input.requirement == ToolRequirement.REQUIRED && input.tools.isEmpty())
            throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型请求或工具要求无效")
        if (input.requirement != ToolRequirement.NONE) for (tool in input.tools)
            ToolArguments.checkSchema(tool.toResponsesJson().optJSONObject("parameters"))
    }
    protected fun <T> invocation(input: ModelInput, call: () -> T): T {
        if (!busy.compareAndSet(false, true)) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "同一模型会话不能同时推理")
        lock.lock()
        try {
            validate(input)
            cancellation = input.cancellation
            requireOpen()
            return call()
        } finally { cancellation = null; lock.unlock(); busy.set(false) }
    }
    protected fun <T> state(action: () -> T): T {
        if (busy.get() || !lock.tryLock()) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "推理期间不能更改模型续接状态")
        try { requireOpen(); return action() } finally { lock.unlock() }
    }
    protected fun requireBinding(value: ModelContinuation) {
        if (value.binding != binding || value.payload.toByteArray(Charsets.UTF_8).size > 8 * 1024 * 1024)
            throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "模型续接信息与当前绑定不匹配")
    }
    override fun importContinuation(value: ModelContinuation) = state<Unit> {
        requireBinding(value)
        throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "此模型会话没有可导入的续接信息")
    }
    override fun exportContinuation(): ModelContinuation? = state { null }
    protected open fun release() = Unit
    final override fun close() {
        closing = true
        cancellation?.cancel()
        lock.lock()
        try {
            if (closed) return
            release()
            closed = true
        } finally { lock.unlock() }
    }
}

/** Validate complete provider output without dispatching any tools. */
internal class ModelOutput {
    private data class Parts(var id: String? = null, var name: String? = null, val arguments: StringBuilder = StringBuilder())
    private val calls = sortedMapOf<Int, Parts>()
    private val text = StringBuilder()
    private var argumentSize = 0L
    var finish: String? = null
        private set
    var done = false
        private set
    fun accept(event: ChatStreamEvent) {
        if (done) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型在结束事件后继续输出")
        when (event) {
            is ChatStreamEvent.Content -> text.append(event.text)
            is ChatStreamEvent.Finished -> finish = event.reason
            ChatStreamEvent.Done -> done = true
            is ChatStreamEvent.Failure -> throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, event.message)
            is ChatStreamEvent.ToolCallDelta -> {
                if (event.index !in 0 until ModelToolLimits.MAX_CALLS) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型同轮工具调用过多")
                val call = calls.getOrPut(event.index) { Parts() }
                event.id?.let { if (call.id != null && call.id != it) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用身份改变"); call.id = it }
                event.name?.let { if (call.name != null && call.name != it) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用名称改变"); call.name = it }
                argumentSize += event.arguments.orEmpty().length
                if (argumentSize > ModelToolLimits.MAX_ARGUMENT_CHARS) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具参数超过 64000 字")
                call.arguments.append(event.arguments.orEmpty())
            }
        }
    }
    fun complete(input: ModelInput, confirmedCompletion: Boolean = false): List<ToolCall> {
        if (!done || finish !in setOf("stop", "tool_calls")) throw ModelFailure(ModelFailureKind.INCOMPLETE, "模型响应未完整结束")
        val result = calls.values.map { part ->
            val id = part.id?.takeIf(String::isNotBlank) ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用缺少身份")
            val name = part.name?.takeIf(String::isNotBlank) ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具调用缺少名称")
            if (input.requirement == ToolRequirement.NONE || input.tools.none { it.name == name })
                throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型返回未声明的工具")
            val arguments = part.arguments.toString()
            try { JSONObject(arguments) } catch (error: Exception) { throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "工具参数不是完整 JSON 对象", error) }
            ToolCall(id, name, arguments)
        }
        validateModelCalls(result, input.tools, input.requirement, input.messages)
        if (result.isEmpty() && text.isBlank()) {
            val message = "模型未返回内容或工具调用"
            throw if (confirmedCompletion && finish == "stop") ModelFailure.confirmedEmptyOutput(message)
            else ModelFailure(ModelFailureKind.INVALID_OUTPUT, message)
        }
        return result
    }
}
