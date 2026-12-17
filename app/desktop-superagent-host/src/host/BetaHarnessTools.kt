package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.api.model.ToolFailureCause
import com.mindtravel.reduction.runtime.api.model.ToolFailureEffect
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import org.json.JSONObject

/**
 * The beta main session's shelf. The harness group already decided which wrapped tools are
 * visible; this adds `submit_reply`, which belongs to the main session's group rather than to an
 * unconditional exception.
 */
internal fun betaHarnessTools(
    info: SessionInfo,
    tools: HarnessTools,
    grant: TicketGrant = TicketGrant.readOnly()
): HarnessTools =
    if (info.role == SessionRole.orchestrator) MasterToolShelf(tools, grant) else tools

internal interface ToolBatchGuard {
    fun checkBatch()
}

internal class MasterToolShelf(
    private val wrapped: HarnessTools,
    private val grant: TicketGrant
) : HarnessTools {
    private val reply = SubmitReplyTool()

    private fun keepsReply() = grant.permitsGroup(TicketGrant.HARNESS_MAIN)

    override val delivery get() = if (keepsReply()) ChatSession.ReplyPolicy else wrapped.delivery

    override fun declarations(): List<ToolSpec> =
        wrapped.declarations() + if (keepsReply()) listOf(reply.spec) else emptyList()

    override fun prepare(calls: List<ToolCall>) {
        val remaining = calls.filter { it.name != SubmitReplyTool.NAME }
        if (remaining.isEmpty()) {
            (wrapped as? ToolBatchGuard)?.checkBatch()
            return
        }
        wrapped.prepare(remaining)
    }

    override fun presentation(call: ToolCall): ToolPresentation =
        if (call.name == SubmitReplyTool.NAME) ToolPresentation(reply.describe(call.arguments))
        else wrapped.presentation(call)

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = when {
        call.name == SubmitReplyTool.NAME -> {
            (wrapped as? ToolBatchGuard)?.checkBatch()
            if (keepsReply()) submit(call) else HarnessToolResult(
                ToolFailures.text(call.name,
                    ToolFailureCause.Reason(ModelText.text("harness/superagent-beta/master/error/unknown_tool")),
                    ToolFailureEffect.NOT_EXECUTED, ToolFailures.schemaOf(reply.spec)), false, "denied")
        }
        else -> wrapped.execute(call, executionId, requestId)
    }

    override fun repeatable(call: ToolCall): Boolean = call.name != SubmitReplyTool.NAME && wrapped.repeatable(call)
    override fun release() = wrapped.release()

    private fun submit(call: ToolCall): HarnessToolResult = try {
        val outcome = reply.executeWithOutcome(call.arguments)
        HarnessToolResult(outcome.text, outcome.status == ToolExecution.Status.SUCCEEDED,
            outcome.errorCode, completion = outcome.completion)
    } catch (failure: ToolProblem) {
        HarnessToolResult(ToolFailures.textFor(failure, call.name, ToolFailures.schemaOf(reply.spec)), false, failure.code)
    } catch (failure: Throwable) {
        HarnessToolResult(ToolFailures.textFor(failure, call.name, ToolFailures.schemaOf(reply.spec)), false, "tool_failed")
    }
}
