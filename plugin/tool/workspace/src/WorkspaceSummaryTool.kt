package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import org.json.JSONObject

/** Replace the summary of the workspace this tool runs in; the project id never comes from an argument. */
class WorkspaceSummaryTool(
    private val summaries: WorkspaceSummaries,
    private val project: String,
    private val now: () -> Long = System::currentTimeMillis
) : ChatTool {
    override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.WORKSPACE,
        resources = setOf(CapabilityResource.PATHS))
    override val spec: ToolSpec get() = specification

    private class TooLong(val count: Int) : IllegalArgumentException(
        "摘要不能超过 $MAX_CODE_POINTS 字，当前 $count 字")

    override fun executeWithOutcome(argumentsJson: String): ToolExecution = try {
        ToolExecution(execute(argumentsJson))
    } catch (long: TooLong) {
        val result = JSONObject().put("saved", false).put("retry", false)
            .put("message",ModelText.text("tool/workspace_summary/too_long"))
            .put("limit",MAX_CODE_POINTS).put("length",long.count)
        ToolExecution(result.toString(),status=ToolExecution.Status.FAILED,errorCode="summary_too_long")
    }

    override fun execute(argumentsJson: String): String {
        val arguments = JSONObject(argumentsJson)
        require(arguments.keySet() == setOf("text")) { "只接受 text 参数" }
        val text = arguments.opt("text") as? String ?: throw IllegalArgumentException("text 必须是字符串")
        val codePoints = text.codePointCount(0, text.length)
        require(text.isNotBlank()) { "摘要不能为空" }
        if (codePoints > MAX_CODE_POINTS) throw TooLong(codePoints)
        require(text.none { it.isISOControl() }) { "摘要不能包含控制字符" }
        val at = now()
        summaries.replace(project, text, at)
        return JSONObject().put("project", project).put("text", text).put("at", at).toString()
    }

    companion object {
        const val NAME = "workspace_summary"
        const val MAX_CODE_POINTS = 200

        private val specification = ToolSpec(NAME,
            ModelText.text("tool/workspace_summary/description"),
            listOf(ToolParam("text", ModelText.text("tool/workspace_summary/param/text"))))
    }
}
