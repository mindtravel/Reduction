package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import org.json.JSONObject

/** The beta main session's whole tool shelf: read, route and answer; everything else is not granted. */
internal fun betaHarnessTools(
    info: SessionInfo,
    tools: HarnessTools,
    grant: TicketGrant = TicketGrant.readOnly()
): HarnessTools =
    if (info.role == SessionRole.orchestrator) MasterToolShelf(tools, grant) else tools

internal class MasterToolShelf(
    private val wrapped: HarnessTools,
    private val grant: TicketGrant
) : HarnessTools {
    private val reply = SubmitReplyTool()

    /** The shelf is a view of the grant: a tool appears only when the grant names its capability. */
    private fun kept(name: String) = grant.permitsCapability(name)

    override fun declarations(): List<ToolSpec> =
        wrapped.declarations().filter { kept(it.name) } + reply.spec

    override fun prepare(calls: List<ToolCall>) {
        // submit_reply belongs to this shelf; the wrapped catalog does not declare it.
        val delegated = calls.filter { it.name != SubmitReplyTool.NAME && kept(it.name) }
        if (delegated.isNotEmpty()) wrapped.prepare(delegated)
    }

    override fun presentation(call: ToolCall): ToolPresentation = when {
        call.name == SubmitReplyTool.NAME -> ToolPresentation(reply.describe(call.arguments))
        kept(call.name) -> wrapped.presentation(call)
        else -> ToolPresentation(call.name)
    }

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = when {
        call.name == SubmitReplyTool.NAME -> submit(call)
        kept(call.name) -> wrapped.execute(call, executionId, requestId)
        else -> HarnessToolResult(
            JSONObject().put("error", ModelText.text("harness/superagent-beta/master/error/unknown_tool")).toString(), false, "denied")
    }

    private fun submit(call: ToolCall): HarnessToolResult = try {
        val outcome = reply.executeWithOutcome(call.arguments)
        HarnessToolResult(outcome.text, outcome.status == ToolExecution.Status.SUCCEEDED,
            outcome.errorCode, completion = outcome.completion)
    } catch (failure: ToolProblem) {
        HarnessToolResult(failure.message ?: failure.code, false, failure.code)
    } catch (failure: Throwable) {
        HarnessToolResult(failure.message ?: failure.javaClass.simpleName, false, "tool_failed")
    }
}
