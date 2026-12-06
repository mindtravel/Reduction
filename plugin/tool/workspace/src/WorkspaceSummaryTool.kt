package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import org.json.JSONObject

/** Replace the summary of the workspace this tool runs in; the project id never comes from an argument. */
class WorkspaceSummaryTool(
    private val summaries: WorkspaceSummaries,
    private val project: String,
    private val now: () -> Long = System::currentTimeMillis
) : ChatTool {
    override val spec: ToolSpec get() = specification

    override fun execute(argumentsJson: String): String {
        val arguments = JSONObject(argumentsJson)
        require(arguments.keySet() == setOf("text")) { "只接受 text 参数" }
        val text = arguments.opt("text") as? String ?: throw IllegalArgumentException("text 必须是字符串")
        val codePoints = text.codePointCount(0, text.length)
        require(text.isNotBlank()) { "摘要不能为空" }
        require(codePoints <= MAX_CODE_POINTS) { "摘要不能超过 $MAX_CODE_POINTS 字，当前 $codePoints 字" }
        require(text.none { it.isISOControl() }) { "摘要不能包含控制字符" }
        val at = now()
        summaries.replace(project, text, at)
        return JSONObject().put("project", project).put("text", text).put("at", at).toString()
    }

    companion object {
        const val NAME = "workspace_summary"
        const val MAX_CODE_POINTS = 200

        private val specification = ToolSpec(NAME,
            "记录这个工作区是什么、保存了哪些材料、最近做了什么，一段不超过 $MAX_CODE_POINTS 字的摘要，每次整段替换。" +
                "完成工作后，如果工作区的内容或用途有变化就更新，没有变化就不要动，还没有摘要时先写第一份。",
            listOf(ToolParam("text", "这个工作区的新摘要全文，最多 $MAX_CODE_POINTS 字。")))
    }
}
