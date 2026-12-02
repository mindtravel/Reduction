package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolAuthority
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject

/** One catalog executes the installed providers; its registration order also defines its stable model declaration order. */
class ProviderToolCatalog(
    private val context: ToolContext,
    providers: List<ToolProvider>,
    private val authority: WorkspaceToolAuthority
) : ToolCatalog {
    private val registry = ToolRegistry(providers.flatMap { it.tools(context) }, declaration = { it }, observe = ::observe)
    init { context.bind(this) }

    override fun specs() = registry.specs()
    override fun summary(name: String, arguments: String) = registry.summary(name, arguments)
    override fun announces(name: String, arguments: String) = registry.announces(name, arguments)
    override fun origins() = authority.origins()
    override fun effect(name: String, arguments: JSONObject) = authority.effect(name, arguments)
    override fun requireEnabled(name: String) {
        context.signal.ensureActive()
        context.binding.checkActive()
        authority.requireEnabled(name)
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
        return try {
            val around = context.binding.aroundCall
            if (around == null) authorized(raw) else around(active.invocation, raw, trace, ::authorized)
        } catch (denied: ToolProblem) {
            ToolExecution(denied.message.orEmpty(), status = ToolExecution.Status.FAILED, errorCode = denied.code)
        } catch (denied: SecurityException) {
            ToolExecution(denied.message.orEmpty(), status = ToolExecution.Status.FAILED, errorCode = "permission")
        } catch (invalid: org.json.JSONException) {
            ToolExecution(invalid.message.orEmpty(), status = ToolExecution.Status.FAILED, errorCode = "invalid_arguments")
        } catch (invalid: IllegalArgumentException) {
            // Arguments a tool rejects while they are being authorized are the model's to correct (L27), as they
            // are when the tool rejects them during execution. They must not end the turn.
            ToolExecution(invalid.message.orEmpty(), status = ToolExecution.Status.FAILED, errorCode = "invalid_arguments")
        }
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
