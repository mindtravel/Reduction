package com.mindtravel.reduction.app.desktophost.host.tools

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.app.desktophost.host.activity.AgentActivity
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

class ReductionDevelopmentTool(
    private val journal: PersonalLog? = null,
    private val astraOnly: Boolean = false
) : ChatTool {
    override val spec = ToolSpec("develop_reduction","用户说「用 Codex 自迭代」时调用。把当前对话中待办的改动和依据传给 Codex；若没有具体待办，请 Codex 检查默认源码，选择一项有依据的小改进并验证。使用本机配置，无需用户提供仓库目录。返回会话编号、结果和待审查补丁。",listOf(
        ToolParam("prompt","写清改动、验收条件、新增文件路径。Codex 只收到此 prompt 和所选文件；引用对话、PR 或补丁时附上所需原文。"),
        ToolParam("project","本机配置的项目别名，省略时使用默认项目", required = false),
        ToolParam("files","1 到 32 个已有、Git 已跟踪的 Reduction 源码文件，以换行分隔。仓库根目录自动定位，填相对路径。支持 js/mjs/kt/kts/css/html/md/py/cs/sh 和 .github/workflows 下的 YAML。省略时使用项目配置的默认文件。", required = false)
    ))
    override fun execute(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        val activity = AgentActivity.begin("改代码", args.getString("prompt"), true)
        return try {
            val process = DesktopRuntime.platform.execution.python("dev/maintenance/session/develop.py")
            val input = JSONObject().put("astraOnly", astraOnly).put("prompt",args.getString("prompt"))
                .put("project",args.optString("project"))
                .put("files",args.optString("files").lines().map(String::trim).filter(String::isNotEmpty))
            process.outputStream.bufferedWriter().use { it.write(input.toString()) }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val ok = process.waitFor() == 0
            val record = runCatching { JSONObject(output) }.getOrNull()
            journal?.worker(
                if (ok) "develop" else "develop.failed",
                job = record?.optString("job").orEmpty(),
                result = if (record == null) output.takeLast(1600) else record.optString("result")
            )
            check(ok) { output.takeLast(1600) }
            output
        } finally {
            AgentActivity.end(activity)
        }
    }
}
