package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolAuthority
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** One catalog executes the installed providers; its registration order also defines its stable model declaration order. */
class ProviderToolCatalog(
    private val context: ToolContext,
    providers: List<ToolProvider>,
    private val authority: WorkspaceToolAuthority
) : ToolCatalog {
    private val registry = ToolRegistry(providers.flatMap { it.tools(context) }, declaration = { it }, observe = ::observe)
    init { context.bind(this) }

    /** A tool this workspace may not call now is not shown, so the model never has to find that out by failing. */
    override fun specs(): List<ToolSpec> {
        val all = registry.specs()
        val usable = authority.enabled(all.map { it.name })
        return all.filter { it.name in usable }
    }
    override fun summary(name: String, arguments: String) = registry.summary(name, arguments)
    override fun announces(name: String, arguments: String) = registry.announces(name, arguments)
    override fun origins() = authority.origins()
    override fun effect(name: String, arguments: JSONObject) = authority.effect(name, arguments)
    override fun requireEnabled(name: String) {
        // Cancellation and a changed binding/assignment are host facts, not tool failures: keep them
        // as aborts. The authority's own ToolProblem (permission, disabled) is still a model-visible result.
        try {
            context.signal.ensureActive()
            context.binding.checkActive()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw ToolInvocationAborted(error.message ?: "工作区状态已变化", error)
        }
        try {
            authority.requireEnabled(name)
        } catch (denied: ToolProblem) {
            throw denied
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw ToolInvocationAborted(error.message ?: "工作区状态已变化", error)
        }
    }
    override fun authorize(name: String, arguments: JSONObject) {
        requireEnabled(name)
        context.binding.authorize(name, arguments)
        authority.authorize(name, arguments)
    }

    /** ToolRegistry creates one span for this invocation and passes the same one to audit and execution. */
    private fun observe(name: String, raw: String, trace: DiagnosticSpan?, dispatch: (String) -> ToolExecution): ToolExecution {
        val active = context.current()
        fun authorized(arguments: String): ToolExecution {
            authorize(name, JSONObject(arguments))
            active.executed = true
            return dispatch(arguments)
        }
        // Authorization failures are classified once by ToolRegistry, together with execution failures.
        val around = context.binding.aroundCall
        return if (around == null) authorized(raw) else around(active.invocation, raw, trace, ::authorized)
    }

    @Synchronized override fun execute(call: ToolCall, executionId: String, requestId: String, diagnostic: DiagnosticSpan?): ToolResult {
        require(executionId.isNotBlank() && requestId.isNotBlank() && call.id.isNotBlank())
        val invocation = ToolInvocation(executionId, requestId, call.id, call.name)
        return context.withInvocation(invocation) { active ->
            val outcome = registry.executeWithOutcome(call.name, call.arguments, if (active.nestedCall) null else call.id,
                executionId, diagnostic ?: context.binding.diagnostic, requestId)
            val pictures = if (active.executed && outcome.status == ToolExecution.Status.SUCCEEDED) registry.pictures(call.name) else emptyList()
            val result = ToolResult(outcome, pictures, active.snapshots.toList())
            context.binding.recordOutcome?.invoke(invocation, result)
            result
        }
    }
}
