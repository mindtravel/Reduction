package com.mindtravel.reduction.plugin.harness.legacy.core

import com.mindtravel.reduction.runtime.permissions.workspaceDirectories

import com.mindtravel.reduction.runtime.api.workflow.StaffExecutionReceipt
import com.mindtravel.reduction.runtime.api.workflow.StaffExecutorRoute
import com.mindtravel.reduction.runtime.api.workflow.StaffExecutor
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import org.json.JSONArray
import org.json.JSONObject

/** Reads and reconciles evidence from existing legacy executions. */
class AgentHarness(
    private val executor: StaffExecutor,
    private val directories: List<AgentDirectory> = emptyList(),
    private val projectWorkspaceScript: (() -> String)? = null
) {
    val route: StaffExecutorRoute get() = executor.route
    val capturesFinalReceipt: Boolean get() = executor.capturesFinalReceipt

    internal fun routeIssue(expected: StaffExecutorRoute?): String? =
        if (expected != null && (!isConfigured || route != expected)) "原执行主机不可用，请恢复对应的主机设置与配对" else null

    private fun checkRoute(expected: StaffExecutorRoute?) {
        routeIssue(expected)?.let { error(it) }
    }

    fun projectWorkspace(op: String, project: String, workspace: String, scope: List<String>, seal: String = "",
        expected: StaffExecutorRoute? = null): JSONObject {
        checkRoute(expected)
        val script = requireNotNull(projectWorkspaceScript) { "主机缺少项目工作区脚本" }.invoke()
        val bound = workspaceDirectories(project, directories)
        val request = JSONObject().put("op", op).put("project", project).put("workspace", workspace)
            .put("scope", JSONArray(scope)).put("grants", JSONArray(bound.map { it.toJson() })).put("seal", seal)
            .put("excludedDirectories", JSONArray((directories - bound.toSet()).map { it.path }))
        val output = executor.projectWorkspace(script, request)
        val last = output.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty()
        return try {
            JSONObject(last).also { require(it.has("ok")) { "缺少工作区结果" } }
        } catch (e: Exception) {
            throw IllegalStateException("项目工作区没有返回有效结果：" + output.trim().takeLast(600), e)
        }
    }
    fun checkReady() = executor.checkReady()

    val isConfigured: Boolean get() = executor.isConfigured

    fun progress(folder: String, id: String, expected: StaffExecutorRoute? = null): StaffExecutionReceipt.Progress {
        checkRoute(expected)
        return executor.progress(folder, id)
    }

    fun stop(folder: String, id: String, expected: StaffExecutorRoute? = null): Boolean {
        checkRoute(expected)
        return executor.stop(folder, id)
    }

    /** WSL performs the optional diff inside the read-only reporting sandbox. Native staff deliver their own receipt. */
    fun changes(folder: String, expected: StaffExecutorRoute? = null): String {
        checkRoute(expected)
        return executor.changes(folder)
    }

    companion object {
        /** A path as the computer's shell should read it: "~/" at its start is the home directory there. */
        fun path(value: String): String = if (value.startsWith("~/")) "\"\$HOME\"/" + quote(value.removePrefix("~/")) else quote(value)

        fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    }
}
