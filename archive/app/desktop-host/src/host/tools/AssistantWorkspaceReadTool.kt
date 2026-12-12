package com.mindtravel.reduction.app.desktophost.host.tools

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/** A read-only projection of the same current-binding ledgers used by workspace views. */
internal class AssistantWorkspaceReadTool(
    private val access: AssistantWorkspaceAccess,
    private val currentAccess: () -> AssistantWorkspaceAccess,
    private val directory: StaffDirectory,
    private val questions: (String) -> JSONArray
) : ChatTool {
    val version: String = access.version().toString()

    override val spec = ToolSpec(
        "read_workspace",
        "只读盘点当前已授权工作区的未完成任务、阻塞、待验收和待用户回答问题。先用 directory 查看工作区及待办数量，再按 project 读取 tasks 或 questions；有 nextOffset 时继续读取。结果来自当前绑定账本，不会交办、回答或验收。",
        listOf(
            ToolParam("view", "directory 工作区及待办数量；tasks 未完成任务；questions 尚待用户回答或验收的问题。默认 directory。", required = false, choices = listOf("directory", "tasks", "questions")),
            ToolParam("project", "directory 返回的工作区名称；tasks、questions 必填。", required = false),
            ToolParam("offset", "从 0 开始；继续分页时填上次 nextOffset。每页最多 30 条。", required = false, jsonType = JsonType.Integer)
        )
    )

    override fun describe(argumentsJson: String) = "读取工作区待办"

    private fun checkAccess() {
        require(access == currentAccess()) { "工作区授权或绑定已变化，请重新取得工具目录" }
    }

    override fun execute(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        require(args.keySet().all { it in setOf("view", "project", "offset", "summary") }) { "只读盘点不接受写入或回答参数" }
        require(!args.has("summary") || args.opt("summary") is String) { "summary 应为文本" }
        val view = if (args.has("view")) args.opt("view") as? String ?: error("view 应为文本") else "directory"
        require(view in setOf("directory", "tasks", "questions")) { "未知的工作区只读视图" }
        val offsetValue = if (args.has("offset")) args.opt("offset") else 0
        require(offsetValue is Int && offsetValue >= 0) { "offset 应为非负整数" }
        val offset = offsetValue
        val project = if (args.has("project")) args.opt("project") as? String ?: error("project 应为文本") else null
        require(if (view == "directory") project == null else !project.isNullOrBlank()) { "请用 directory 返回的 project 读取 tasks 或 questions" }
        checkAccess()
        val grants = access.bindings.associate { it.first.projectId to it.second }
        val workspaces = directory.phoneDirectory().objects().filter {
            grants[it.getString("id")] == it.getString("scope")
        }.sortedBy { it.getString("id") }
        val result = if (view == "directory") {
            page(workspaces, offset) { workspace ->
                val pending = allPending(workspace)
                JSONObject().put("project", workspace.getString("id"))
                    .put("pendingTasks", pending.size).put("pendingQuestions", pendingQuestions(workspace, pending).size)
            }
        } else {
            val workspace = workspaces.singleOrNull { it.getString("id") == project }
                ?: error("工作区未授权或未绑定")
            if (view == "tasks") {
                page(allPending(workspace), offset) { projectFields(it, TASK_FIELDS) }
            } else {
                page(pendingQuestions(workspace, allPending(workspace)), offset) { projectFields(it, QUESTION_FIELDS) }
            }.put("project", project)
        }.put("view", view)
        checkAccess()
        return result.toString()
    }

    private fun query(workspace: JSONObject) = JSONObject().put("project", workspace.getString("id"))
        .put("scope", workspace.getString("scope")).put("overview", true).put("filter", "pending")

    /** One ledger projection precedes pagination, including membership for later-page questions. */
    private fun allPending(workspace: JSONObject) = directory.phonePendingTasks(query(workspace))

    private fun pendingQuestions(workspace: JSONObject, tasks: List<JSONObject>): List<JSONObject> {
        val targets = tasks.mapTo(mutableSetOf()) { it.getString("target") }
        val project = workspace.getString("id")
        return directory.phoneRead(query(workspace)) { questions(project) }.objects().filter { question ->
            question.optString("project") == project && !question.optBoolean("answered") &&
                when (question.optString("subject")) {
                    "chat", "mention" -> true
                    "chief" -> "chief/" + question.getString("order") in targets
                    else -> "order/" + question.getString("order") in targets
                }
        }.sortedBy { it.getString("version") }
    }

    private fun <T> page(rows: List<T>, offset: Int, project: (T) -> JSONObject) =
        pagination(rows.size, offset, rows.drop(offset).take(PAGE_SIZE).map(project))

    private fun pagination(total: Int, offset: Int, items: List<JSONObject>) =
        JSONObject().put("total", total).put("offset", offset).put("items", JSONArray(items)).apply {
            val next = offset.toLong() + items.size
            if (next < total && items.isNotEmpty()) put("nextOffset", next)
        }

    private fun projectFields(source: JSONObject, fields: Set<String>) = JSONObject().apply {
        for (field in fields) if (source.has(field)) put(field, source.get(field))
    }

    companion object {
        private const val PAGE_SIZE = 30
        private val TASK_FIELDS = setOf("project", "target", "kind", "id", "title", "status", "phase",
            "updated", "topic", "attemptCount", "userQuestion", "awaitingApproval", "planId", "nodeId", "number", "orderId")
        private val QUESTION_FIELDS = setOf("project", "order", "version", "subject", "kind", "title", "text",
            "context", "background", "choices", "event", "decision", "ticket", "revision")
    }
}
