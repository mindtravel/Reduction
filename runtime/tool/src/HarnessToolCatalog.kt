package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.harness.loop.HarnessToolResult
import com.mindtravel.reduction.harness.loop.HarnessTools
import com.mindtravel.reduction.harness.loop.ToolPresentation
import com.mindtravel.reduction.model.chat.ToolRequirement
import com.mindtravel.reduction.model.chat.validateModelCalls
import com.mindtravel.reduction.model.chat.ToolCall
import com.mindtravel.reduction.runtime.diagnostics.DiagnosticSpan

/** Present and dispatch the bound catalog through the model loop without registering a second copy. */
fun ToolCatalog.asHarnessTools(diagnostic: DiagnosticSpan? = null): HarnessTools = object : HarnessTools {
    override fun declarations() = specs()
    override fun prepare(calls: List<ToolCall>) { validateModelCalls(calls, specs(), ToolRequirement.AUTO) }
    override fun presentation(call: ToolCall) = ToolPresentation(summary(call.name, call.arguments), announces(call.name, call.arguments))
    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        val result = this@asHarnessTools.execute(call, executionId, requestId, diagnostic)
        val outcome = result.execution
        val succeeded = outcome.status == ToolExecution.Status.SUCCEEDED
        return HarnessToolResult(outcome.text, succeeded, outcome.errorCode, result.pictures,
            if (succeeded && outcome.awaitingNotification) requireNotNull(outcome.notificationProject) else null)
    }
}
