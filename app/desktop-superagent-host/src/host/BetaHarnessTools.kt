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
import org.json.JSONObject

/** The beta main session's whole tool shelf: read, route and answer; everything else is hidden. */
internal fun betaHarnessTools(info: SessionInfo, tools: HarnessTools): HarnessTools =
    if (info.role == SessionRole.orchestrator) MasterToolShelf(tools) else tools

internal class MasterToolShelf(private val wrapped: HarnessTools) : HarnessTools {
    private val reply = SubmitReplyTool()

    override fun declarations(): List<ToolSpec> =
        wrapped.declarations().filter { it.name in KEPT } + reply.spec

    override fun prepare(calls: List<ToolCall>) {
        val delegated = calls.filter { it.name in KEPT }
        if (delegated.isNotEmpty()) wrapped.prepare(delegated)
    }

    override fun presentation(call: ToolCall): ToolPresentation = when {
        call.name == SubmitReplyTool.NAME -> ToolPresentation(reply.describe(call.arguments))
        call.name in KEPT -> wrapped.presentation(call)
        else -> ToolPresentation(call.name)
    }

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = when {
        call.name == SubmitReplyTool.NAME -> submit(call)
        call.name in KEPT -> wrapped.execute(call, executionId, requestId)
        else -> HarnessToolResult(
            JSONObject().put("error", ModelText.text("harness/superagent-beta/master/error/unknown_tool")).toString(), false, "unknown_tool")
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

    companion object {
        /** Declarations the beta main session may use; everything upstream hides behind this set. */
        val KEPT = linkedSetOf(
            "orchestrator_route", "orchestrator_read", "orchestrator_ticket_note", "search_cards", "read_card")
    }
}
