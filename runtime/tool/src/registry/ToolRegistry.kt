package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.model.ToolCall

import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.ToolFailures
import com.mindtravel.reduction.runtime.tool.ToolInvocationAborted
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/**
 * The tools the assistant has in one reply. Every tool takes one more argument than it
 * declares: a summary of the call, written by the assistant, which is what the user sees.
 */
class ToolRegistry(
    tools: List<ChatTool>,
    /** Where answers too long to hand over at once are kept whole; null hands every answer over as it is. */
    private val long: LongResults? = null,
    private val declaration: ((ToolSpec) -> ToolSpec)? = null,
    private val observe: ((String, String, com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, (String) -> ToolExecution) -> ToolExecution)? = null,
    private val diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null,
    authorizer: CapabilityAuthorizer = CapabilityAuthorizer.ALLOW,
    confirmation: ConfirmationGate = ConfirmationGate.ALLOW,
    profile: CapabilityProfiler = CapabilityProfiles.DEFAULT
) : HarnessTools {
    private val byName = buildMap {
        val registered = if (long == null) tools else tools + ReadMoreTool(long)
        for (tool in registered) {
            val name = tool.spec.name
            require(put(name, tool) == null) { "重复的工具名：$name" }
        }
    }
    private val capabilities = CapabilityRegistry(byName.values.map { tool ->
        val hint = profile.profile(tool)
        Capability(
            name = tool.spec.name,
            declared = { declaredSpec(tool) },
            risk = hint.risk,
            resources = hint.resources,
            provider = hint.provider,
            timeoutMillis = hint.timeoutMillis,
            keepsWholeResult = tool is ReadMoreTool || tool.spec.name == "card",
            execute = { arguments, trace ->
                if (trace != null && tool is com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool)
                    tool.executeWithDiagnostic(arguments, trace)
                else tool.executeWithOutcome(arguments)
            }
        )
    })
    private val dispatcher = CapabilityDispatcher(capabilities, long, authorizer, confirmation)

    private fun declaredSpec(tool: ChatTool): ToolSpec {
        val spec = tool.spec
        return declaration?.invoke(spec) ?: if (spec.hasSuppliedDeclaration || spec.parameters.any { it.name == SUMMARY.name } ||
            spec.name in com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol.names ||
            tool is com.mindtravel.reduction.runtime.loading.tool.StructuredReplyTool) spec
            else spec.copy(parameters = listOf(SUMMARY) + spec.parameters)
    }

    fun specs(): List<ToolSpec> = dispatcher.specs()

    override fun declarations() = specs()

    override fun prepare(calls: List<ToolCall>) = dispatcher.prepare(calls)

    override fun presentation(call: ToolCall) = ToolPresentation(summary(call.name, call.arguments))

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        val result = executeWithOutcome(call.name, call.arguments, call.id, executionId, modelRequestId = requestId)
        val succeeded = result.status == ToolExecution.Status.SUCCEEDED
        return HarnessToolResult(result.text, succeeded, result.errorCode, pictures(call.name),
            if (succeeded && result.awaitingNotification) requireNotNull(result.notificationProject) else null,
            completion = result.completion)
    }

    fun execute(name: String, argumentsJson: String): String = executeWithOutcome(name, argumentsJson).text

    operator fun contains(name: String): Boolean = name in byName

    fun executeWithOutcome(name: String, argumentsJson: String, modelCallId: String? = null,
                           executionCallId: String = java.util.UUID.randomUUID().toString(),
                           parentDiagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null,
                           modelRequestId: String? = null): ToolExecution {
        val parent=parentDiagnostic ?: diagnostic
        val refs=JSONObject().put("tool", name).put("executionCallId", executionCallId)
            .putOpt("modelCallId", modelCallId).putOpt("requestId", modelRequestId).putOpt("pluginId",
                (byName[name] as? com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool)?.diagnosticPluginId)
        if(parentDiagnostic!=null) {
            refs.put("invocationSource",if (modelCallId == null) "nested_tool" else "model_tool")
                .putOpt("parentExecutionCallId",parentDiagnostic.businessRefs.optString("executionCallId").takeIf(String::isNotBlank))
                .putOpt("parentModelCallId",parentDiagnostic.businessRefs.optString("modelCallId").takeIf(String::isNotBlank))
            if(modelCallId==null) refs.put("modelCallId",JSONObject.NULL)
            if(byName[name] !is com.mindtravel.reduction.runtime.loading.tool.DiagnosticChatTool) refs.put("pluginId",JSONObject.NULL)
        }
        val trace = parent?.child("tool", refs)
        trace?.event("tool.requested", JSONObject().put("name",name).put("arguments",argumentsJson))
        trace?.event("tool.authorization", JSONObject().put("allowed", name in byName)
            .put("scope", "dispatch").put("policy", "bound_tool_registry")
            .put("requestedArguments", argumentsJson).put("effectiveArguments", argumentsJson)
            .putOpt("declaration", byName[name]?.spec?.toJson()))
        val started = System.nanoTime()
        return try {
            val result = observe?.invoke(name, argumentsJson, trace) { raw -> perform(name, raw, trace) }
                ?: perform(name, argumentsJson, trace)
            trace?.event("tool.returned", JSONObject().put("text",result.text).put("status",result.status.name)
                .put("errorCode",result.errorCode).put("elapsedNs",System.nanoTime()-started)
                .put("awaitingNotification",result.awaitingNotification).put("notificationProject",result.notificationProject)
                .put("receipts",org.json.JSONArray(result.receipts.map { receipt -> JSONObject().put("kind",receipt.kind)
                    .put("ref",receipt.ref).put("revision",receipt.revision) })),if (result.status == ToolExecution.Status.SUCCEEDED) "ok" else "failed")
            result
        } catch (error: Exception) {
            // Cancellation and a no-longer-trustworthy host state end the turn as before. Every other
            // failure, including authorization and execution exceptions, becomes a result the model
            // can read and correct. This is the single place a tool invocation turns into a result.
            if (error is java.util.concurrent.CancellationException) {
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
            val failure = ToolFailures.resultFor(error)
            trace?.event("tool.returned", JSONObject().put("text",failure.text).put("status",failure.status.name)
                .put("errorCode",failure.errorCode).put("elapsedNs",System.nanoTime()-started)
                .put("awaitingNotification",failure.awaitingNotification).put("notificationProject",failure.notificationProject)
                .put("receipts",org.json.JSONArray()),"failed")
            failure
        }
    }

    private fun perform(name: String, argumentsJson: String, trace: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?): ToolExecution {
        byName[name]?.let { tool ->
            trace?.event("tool.executing",JSONObject().put("name",name).put("arguments",argumentsJson).put("declaration",tool.spec.toJson()))
        }
        // The dispatcher decides unknown tools, authorization, confirmation, timeout, failures and long results.
        // A long answer is handed over a piece at a time and kept whole; the tool that fetches pieces is not itself cut.
        return dispatcher.dispatch(name, argumentsJson, trace) { answer ->
            trace?.event("tool.raw_result",JSONObject().put("text",answer.text).put("status",answer.status.name).put("errorCode",answer.errorCode))
        }
    }

    /** The pictures that go with the answer the named tool has just given. */
    fun pictures(name: String): List<ChatImage> = runCatching { byName[name]?.pictures() }.getOrNull().orEmpty()

    /** One short line saying what this call does: the assistant's own words, or the tool's. */
    fun summary(name: String, argumentsJson: String): String {
        val written = runCatching { JSONObject(argumentsJson).stringOrNull(SUMMARY.name) }.getOrNull()
        val line = written?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            .ifBlank { runCatching { byName[name]?.describe(argumentsJson) }.getOrNull().orEmpty() }
            .ifBlank { name }
        return if (line.length <= SUMMARY_CHARS) line else line.take(SUMMARY_CHARS) + "…"
    }


    private companion object {
        const val SUMMARY_CHARS = 40

        val SUMMARY = ToolParam(
            "summary",
            ModelText.text("tool/registry/param/summary"),
            required = true
        )
    }
}
