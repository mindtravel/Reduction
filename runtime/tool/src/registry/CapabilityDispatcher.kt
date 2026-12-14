package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.InvalidToolCall
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.inspectModelCalls
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.ToolFailures
import com.mindtravel.reduction.runtime.tool.ToolInvocationAborted
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The single place a capability call becomes a result: validation, authorization, confirmation,
 * timeout, failure classification, cancellation and long-result handling live here. Sources only
 * supply capabilities and never reimplement those steps.
 */
class CapabilityDispatcher(
    capabilities: List<Capability>,
    private val long: LongResults? = null,
    private val authorizer: CapabilityAuthorizer = CapabilityAuthorizer.ALLOW,
    private val confirmation: ConfirmationGate = ConfirmationGate.ALLOW
) {
    private val byName: Map<String, Capability> = buildMap {
        for (capability in capabilities) require(put(capability.name, capability) == null) { "重复的工具名：${capability.name}" }
    }

    fun specs(): List<ToolSpec> = byName.values.map { it.declaration }

    fun find(name: String): Capability? = byName[name]

    operator fun contains(name: String): Boolean = name in byName

    /**
     * Per-call argument problems in the same shape the model loop already handles. A single bad
     * call becomes that tool's failure and the turn continues; the loop owns the three-call budget.
     */
    fun inspect(calls: List<ToolCall>): List<InvalidToolCall> =
        inspectModelCalls(calls, specs(), ToolRequirement.AUTO)

    fun dispatch(
        name: String,
        argumentsJson: String,
        diagnostic: DiagnosticSpan? = null,
        onRawResult: ((ToolExecution) -> Unit)? = null
    ): ToolExecution {
        val capability = find(name)
            ?: return ToolExecution(ModelText.text("runtime/tool/unknown_tool", "name" to name),
                status = ToolExecution.Status.FAILED, errorCode = "unknown_tool")
        val arguments = try {
            JSONObject(argumentsJson)
        } catch (failure: Exception) {
            return ToolExecution("工具 $name 的参数必须是完整的 JSON 对象", status = ToolExecution.Status.FAILED,
                errorCode = "invalid_arguments")
        }
        val raw = try {
            execute(capability, argumentsJson, arguments, diagnostic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (aborted: ToolInvocationAborted) {
            throw aborted
        } catch (failure: Exception) {
            ToolFailures.resultFor(failure)
        }
        onRawResult?.invoke(raw)
        if (long == null || capability.keepsWholeResult) return raw
        return raw.copy(text = long.first(name, raw.text))
    }

    private fun execute(
        capability: Capability,
        argumentsJson: String,
        arguments: JSONObject,
        diagnostic: DiagnosticSpan?
    ): ToolExecution {
        if (!authorizer.authorize(capability, arguments)) {
            return ToolExecution("已拒绝 ${capability.name}：当前没有授权",
                status = ToolExecution.Status.FAILED, errorCode = "permission")
        }
        if (capability.risk == CapabilityRisk.IRREVERSIBLE && !confirmation.confirm(capability, arguments)) {
            return ToolExecution("已停止 ${capability.name}：需要用户确认后才能执行",
                status = ToolExecution.Status.FAILED, errorCode = "denied")
        }
        val timeout = capability.timeoutMillis
        return if (timeout == null) capability.execute(argumentsJson, diagnostic)
        else withTimeout(capability, timeout) { capability.execute(argumentsJson, diagnostic) }
    }

    private fun withTimeout(capability: Capability, millis: Long, work: () -> ToolExecution): ToolExecution {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "capability-${capability.name}").apply { isDaemon = true }
        }
        try {
            val future = executor.submit(Callable { work() })
            return try {
                future.get(millis, TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                future.cancel(true)
                ToolExecution("工具执行超时：${capability.name}", status = ToolExecution.Status.FAILED, errorCode = "timeout")
            } catch (failed: ExecutionException) {
                when (val cause = failed.cause) {
                    is CancellationException -> throw cause
                    is ToolInvocationAborted -> throw cause
                    is Exception -> throw cause
                    else -> throw failed
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
