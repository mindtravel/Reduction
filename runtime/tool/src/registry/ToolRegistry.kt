package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolAuthority
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import com.mindtravel.reduction.runtime.tool.ToolContext
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.tool.ToolInvocation
import com.mindtravel.reduction.runtime.tool.ToolInvocationAborted
import com.mindtravel.reduction.runtime.tool.ToolProvider
import com.mindtravel.reduction.runtime.tool.ToolResult
import java.util.concurrent.CancellationException
import org.json.JSONObject

/**
 * The tools the assistant has in one reply, and the one catalogue a workspace executes.
 * Every tool takes one more argument than it declares: a summary of the call, written by
 * the assistant, which is what the user sees.
 */
class ToolRegistry(
    tools: List<ChatTool>,
    /** Where answers too long to hand over at once are kept whole; null hands every answer over as it is. */
    private val long: LongResults? = null,
    private val declaration: ((ToolSpec) -> ToolSpec)? = null,
    private val diagnostic: DiagnosticSpan? = null,
    authorizer: CapabilityAuthorizer = CapabilityAuthorizer.ALLOW,
    confirmation: ConfirmationGate = ConfirmationGate.ALLOW,
    private val context: ToolContext? = null,
    private val authority: WorkspaceToolAuthority? = null,
    private val onRelease: () -> Unit = {}
) : ToolCatalog {
    constructor(context: ToolContext, providers: List<ToolProvider>, authority: WorkspaceToolAuthority) :
        this(providers.flatMap { it.tools(context) }, declaration = { it }, context = context, authority = authority)

    private val dispatcher = CapabilityDispatcher(
        (if (long == null) tools else tools + ReadMoreTool(long)).map { tool ->
            val metadata = tool.metadata
            Capability(
                name = tool.spec.name,
                declared = { declaredSpec(tool) },
                risk = metadata.risk,
                resources = metadata.resources,
                provider = metadata.provider,
                timeoutMillis = metadata.timeoutMillis,
                keepsWholeResult = metadata.keepsWholeResult,
                picturesOf = tool::pictures,
                describeCall = tool::describe,
                diagnosticPluginId = (tool as? com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool)?.diagnosticPluginId,
                execute = { arguments, trace ->
                    if (trace != null && tool is com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool)
                        tool.executeWithDiagnostic(arguments, trace)
                    else tool.executeWithOutcome(arguments)
                }
            )
        }, long, authorizer, confirmation
    )

    init { context?.bind(this) }

    private fun declaredSpec(tool: ChatTool): ToolSpec {
        val spec = tool.spec
        return declaration?.invoke(spec) ?: if (spec.hasSuppliedDeclaration || spec.parameters.any { it.name == SUMMARY.name } ||
            spec.name in com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol.names ||
            tool is com.mindtravel.reduction.runtime.loading.tool.StructuredReplyTool) spec
            else spec.copy(parameters = listOf(SUMMARY) + spec.parameters)
    }

    /** A tool this workspace may not call now is not shown, so the model never has to find that out by failing. */
    override fun specs(): List<ToolSpec> {
        val all = dispatcher.specs()
        val usable = authority?.enabled(all.map { it.name }) ?: return all
        return all.filter { it.name in usable }
    }

    override fun summary(name: String, argumentsJson: String): String {
        val written = runCatching { JSONObject(argumentsJson).stringOrNull(SUMMARY.name) }.getOrNull()
        val line = written?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            .ifBlank { runCatching { dispatcher.find(name)?.describe(argumentsJson) }.getOrNull().orEmpty() }
            .ifBlank { name }
        return if (line.length <= SUMMARY_CHARS) line else line.take(SUMMARY_CHARS) + "…"
    }

    override fun origins() = authority?.origins() ?: JSONObject()

    override fun effect(name: String, arguments: JSONObject) =
        authority?.effect(name, arguments) ?: WorkspaceToolEffect.UNKNOWN

    override fun release() = onRelease()

    override fun requireEnabled(name: String) {
        val context = context ?: return
        val authority = authority ?: return
        // Cancellation and a changed binding/assignment are host facts, not tool failures: keep them
        // as aborts. The authority's own ToolProblem (permission, disabled) is still a model-visible result.
        fun checkBinding() {
            try {
                context.signal.ensureActive()
                context.binding.checkActive()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                throw ToolInvocationAborted(error.message ?: "工作区状态已变化", error)
            }
        }
        try {
            context.signal.ensureActive()
            authority.requireEnabled(name) { checkBinding() }
        } catch (denied: ToolProblem) {
            throw denied
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (aborted: ToolInvocationAborted) {
            throw aborted
        } catch (error: Throwable) {
            throw ToolInvocationAborted(error.message ?: "工作区状态已变化", error)
        }
    }

    override fun authorize(name: String, arguments: JSONObject) {
        requireEnabled(name)
        val context = context ?: return
        context.binding.authorize(name, arguments)
        authority?.authorize(name, arguments)
    }

    fun execute(name: String, argumentsJson: String): String = executeWithOutcome(name, argumentsJson).text

    operator fun contains(name: String): Boolean = name in dispatcher

    @Synchronized
    override fun executeTool(call: ToolCall, executionId: String, requestId: String, diagnostic: DiagnosticSpan?): ToolResult {
        require(executionId.isNotBlank() && requestId.isNotBlank() && call.id.isNotBlank())
        val context = context
        if (context == null) {
            val outcome = executeWithOutcome(call.name, call.arguments, call.id, executionId, diagnostic, requestId)
            val pictures = if (outcome.status == ToolExecution.Status.SUCCEEDED)
                outcome.pictures.ifEmpty { pictures(call.name) } else emptyList()
            return ToolResult(outcome, pictures, emptyList())
        }
        val invocation = ToolInvocation(executionId, requestId, call.id, call.name)
        return context.withInvocation(invocation) { active ->
            val outcome = executeWithOutcome(call.name, call.arguments, if (active.nestedCall) null else call.id,
                executionId, diagnostic ?: context.binding.diagnostic, requestId)
            val pictures = if (active.executed && outcome.status == ToolExecution.Status.SUCCEEDED)
                outcome.pictures.ifEmpty { pictures(call.name) } else emptyList()
            val result = ToolResult(outcome, pictures, active.snapshots.toList())
            context.binding.recordOutcome?.invoke(invocation, result)
            result
        }
    }

    fun executeWithOutcome(name: String, argumentsJson: String, modelCallId: String? = null,
                           executionCallId: String = java.util.UUID.randomUUID().toString(),
                           parentDiagnostic: DiagnosticSpan? = null,
                           modelRequestId: String? = null): ToolExecution {
        val capability = dispatcher.find(name)
        val parent=parentDiagnostic ?: diagnostic
        val refs=JSONObject().put("tool", name).put("executionCallId", executionCallId)
            .putOpt("modelCallId", modelCallId).putOpt("requestId", modelRequestId)
            .putOpt("pluginId", capability?.diagnosticPluginId)
        if(parentDiagnostic!=null) {
            refs.put("invocationSource",if (modelCallId == null) "nested_tool" else "model_tool")
                .putOpt("parentExecutionCallId",parentDiagnostic.businessRefs.optString("executionCallId").takeIf(String::isNotBlank))
                .putOpt("parentModelCallId",parentDiagnostic.businessRefs.optString("modelCallId").takeIf(String::isNotBlank))
            if(modelCallId==null) refs.put("modelCallId",JSONObject.NULL)
            if(capability?.diagnosticPluginId == null) refs.put("pluginId",JSONObject.NULL)
        }
        val trace = parent?.child("tool", refs)
        trace?.event("tool.requested", JSONObject().put("name",name).put("arguments",argumentsJson))
        trace?.event("tool.authorization", JSONObject().put("allowed", capability != null)
            .put("scope", "dispatch").put("policy", "bound_tool_registry")
            .put("requestedArguments", argumentsJson).put("effectiveArguments", argumentsJson)
            .putOpt("declaration", capability?.declaration?.toJson()))
        val started = System.nanoTime()
        return try {
            val result = if (context != null) observe(name, argumentsJson, trace) { raw -> perform(name, raw, trace) }
                else perform(name, argumentsJson, trace)
            if (result.status == ToolExecution.Status.SUCCEEDED) ToolFailures.reset(name)
            trace?.event("tool.returned", JSONObject().put("text",result.text).put("status",result.status.name)
                .put("errorCode",result.errorCode).put("elapsedNs",System.nanoTime()-started)
                .put("awaitingNotification",result.awaitingNotification).put("notificationProject",result.notificationProject)
                .put("receipts",org.json.JSONArray(result.receipts.map { receipt -> JSONObject().put("kind",receipt.kind)
                    .put("ref",receipt.ref).put("revision",receipt.revision).putOpt("previousRevision",receipt.previousRevision) })),if (result.status == ToolExecution.Status.SUCCEEDED) "ok" else "failed")
            result
        } catch (error: Exception) {
            // Cancellation and a no-longer-trustworthy host state end the turn as before. Every other
            // failure, including authorization and execution exceptions, becomes a result the model
            // can read and correct. This is the single place a tool invocation turns into a result.
            if (error is CancellationException) {
                trace?.event("tool.cancelled", JSONObject().put("reason", error.message.orEmpty())
                    .put("executionStopped", true).put("scope", "tool_invocation").put("elapsedNs", System.nanoTime()-started), "cancelled")
                throw error
            }
            if (error is ToolInvocationAborted) {
                trace?.failure("tool.aborted",error,JSONObject().put("elapsedNs",System.nanoTime()-started))
                throw error
            }
            trace?.failure("tool.exception",error)
            trace?.failure("tool.failed",error,JSONObject().put("elapsedNs",System.nanoTime()-started))
            val failure = ToolExecution(
                ToolFailures.textFor(error, name, ToolFailures.schemaOf(dispatcher.find(name)?.declaration)),
                status = ToolExecution.Status.FAILED, errorCode = ToolFailures.codeFor(error))
            trace?.event("tool.returned", JSONObject().put("text",failure.text).put("status",failure.status.name)
                .put("errorCode",failure.errorCode).put("elapsedNs",System.nanoTime()-started)
                .put("awaitingNotification",failure.awaitingNotification).put("notificationProject",failure.notificationProject)
                .put("receipts",org.json.JSONArray()),"failed")
            failure
        }
    }

    /** ToolRegistry creates one span for this invocation and passes the same one to audit and execution. */
    private fun observe(name: String, raw: String, trace: DiagnosticSpan?,
                        dispatch: (String) -> ToolExecution): ToolExecution {
        val context = checkNotNull(context)
        val active = context.current()
        fun authorized(arguments: String): ToolExecution {
            authorize(name, JSONObject(arguments))
            active.executed = true
            return dispatch(arguments)
        }
        // Authorization failures are classified once by the caller, together with execution failures.
        val around = context.binding.aroundCall
        return if (around == null) authorized(raw) else around(active.invocation, raw, trace, ::authorized)
    }

    private fun perform(name: String, argumentsJson: String, trace: DiagnosticSpan?): ToolExecution {
        dispatcher.find(name)?.let { capability ->
            trace?.event("tool.executing",JSONObject().put("name",name).put("arguments",argumentsJson)
                .put("declaration",capability.declaration.toJson()))
        }
        // The dispatcher decides unknown tools, authorization, confirmation, timeout, failures and long results.
        // A long answer is handed over a piece at a time and kept whole; the tool that fetches pieces is not itself cut.
        return dispatcher.dispatch(name, argumentsJson, trace) { answer ->
            trace?.event("tool.raw_result",JSONObject().put("text",answer.text).put("status",answer.status.name).put("errorCode",answer.errorCode))
        }
    }

    /** The pictures that go with the answer the named tool has just given. */
    fun pictures(name: String): List<ChatImage> = runCatching { dispatcher.find(name)?.pictures() }.getOrNull().orEmpty()


    private companion object {
        const val SUMMARY_CHARS = 40

        val SUMMARY = ToolParam(
            "summary",
            ModelText.text("tool/registry/param/summary"),
            required = true
        )
    }
}
