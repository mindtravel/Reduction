package com.mindtravel.reduction.plugin.harness.opencode

import com.mindtravel.reduction.runtime.platform.PlatformProcesses
import com.mindtravel.reduction.runtime.platform.SideHarness
import com.mindtravel.reduction.runtime.platform.SideHarnessContext
import com.mindtravel.reduction.runtime.platform.SideHarnessFactory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.permissions.OpenCodeSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** OpenCode owns its sessions and subprocesses independently of Company work orders. */
class OpenCodeHarness(
    data: File,
    private val settings: () -> OpenCodeSettings,
    private val enabled: () -> Boolean,
    private val privateRoots: List<File> = emptyList(),
    private val platform: PlatformProcesses
) : SideHarness {
    override val id = "opencode"

    private val directories = OpenCodeDirectories(data, privateRoots, platform)
    private val root = directories.root
    private val driver by lazy {
        checkNotNull(javaClass.getResourceAsStream("/harness/opencode.py"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    override fun tools(): List<ChatTool> = listOf(object : ChatTool {
        override val spec = ToolSpec("opencode",
            "在独立 OpenCode 会话中执行任务。start 返回运行编号，status 分页读取结果，stop 停止该运行。" +
                "OpenCode 使用自己的模型和登录。默认使用软件内部工作区，外部目录须来自宿主授权，write 默认 false。", listOf(
                ToolParam("action", "操作", true, listOf("start", "status", "stop")),
                ToolParam("request", "start 的 UUID 请求编号，重试同一请求沿用该编号", false),
                ToolParam("prompt", "start 的任务正文", false),
                ToolParam("directory", "start 使用的已授权外部目录，省略时由软件管理内部工作区", false),
                ToolParam("write", "允许写入本次工作区，外部目录仍须具有读写授权", false, jsonType = JsonType.Boolean),
                ToolParam("session", "续用的 OpenCode 会话编号，留空创建新会话", false),
                ToolParam("run", "status 或 stop 使用 start 返回的运行编号", false),
                ToolParam("offset", "status 续读使用上一页的 nextOffset", false, jsonType = JsonType.Integer),
                ToolParam("timeout", "start 的运行秒数，默认 600，可设 10 至 3600", false, jsonType = JsonType.Integer)
            ))

        override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution = synchronized(this@OpenCodeHarness) {
            val args = JSONObject(argumentsJson)
            require(args.keySet().all { it in setOf("action", "request", "prompt", "directory", "write", "session", "run", "offset", "timeout", "summary") })
            val action = args.getString("action")
            val request = when (action) {
                "start" -> startRequest(args)
                "status", "stop" -> JSONObject().put("action", action)
                    .put("run", UUID.fromString(args.getString("run")).toString())
                    .apply { if (action == "status") put("offset", args.optInt("offset", 0)) }
                else -> throw IllegalArgumentException("未知的 OpenCode 操作")
            }
            val result = invoke(request)
            ToolExecution(directories.visibleResult(result, settings(), stopping = action == "stop").toString())
        }
    })

    private fun startRequest(args: JSONObject): JSONObject {
        if (!enabled()) throw ToolProblem("permission", "OpenCode 插件已停用")
        val cfg = settings()
        val prompt = args.getString("prompt")
        require(prompt.isNotBlank() && prompt.length <= 32000) { "OpenCode 任务正文须为 1 至 32000 字符" }
        val write = args.opt("write") ?: false
        require(write is Boolean) { "OpenCode write 须为布尔值" }
        val selected = directories.select(args.optString("directory", ""), cfg, write)
        val timeout = args.opt("timeout") ?: 600
        require(timeout is Int && timeout in 10..3600) { "OpenCode 超时须为 10 至 3600 秒" }
        val session = args.optString("session", cfg.opencodeSessionId)
        require(session.isEmpty() || session.matches(Regex("ses_[A-Za-z0-9]+"))) { "OpenCode 会话编号无效" }
        return JSONObject().put("action", "start").put("request", UUID.fromString(args.getString("request")).toString())
            .put("prompt", prompt).put("directory", selected.directory.path).put("managedWorkspace", selected.managed)
            .put("write", write).put("session", session)
            .put("timeout", timeout).put("excluded", JSONArray(selected.excluded.map { it.path })).put("driver", driver)
            .apply { System.getenv("REDUCTION_OPENCODE_EXECUTABLE")?.takeIf(String::isNotBlank)?.let { put("executable", it) } }
    }

    /** Call before saving a changed directory grant or disabling the plugin. */
    fun stopAll() {
        val runs = File(root, "runs")
        if (!runs.isDirectory) return
        val terminal = setOf("done", "failed", "timed_out", "cancelled", "interrupted")
        val needsSupervisor = requireNotNull(runs.listFiles()) { "无法读取 OpenCode 运行记录" }.filter(File::isDirectory).any { run ->
            runCatching { JSONObject(File(run, "state.json").readText()).getString("status") !in terminal }.getOrDefault(true)
        }
        if (needsSupervisor) invoke(JSONObject().put("action", "stop_all"))
    }

    override fun <T> updatePermissions(current: WorkspaceDirectoryGrants, proposed: WorkspaceDirectoryGrants, save: () -> T): T = synchronized(this) {
        if (current.agentDirectories != proposed.agentDirectories) stopAll()
        save()
    }

    override fun <T> changePermissions(change: () -> T): T = synchronized(this) {
        stopAll()
        change()
    }

    @Synchronized private fun invoke(request: JSONObject): JSONObject {
        directories.prepareRoot()
        request.put("root", root.absolutePath)
        val python = listOf(DesktopDefaults.linuxTool("python"), "-I", "-c", driver)
        val command = platform.linuxCommand(python, rootDirectory = false)
        val process = try { ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start() }
            catch (error: Exception) { throw ToolProblem("executor_unavailable", "OpenCode 执行端不可用：" + error.message) }
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(request.toString()) }
            val output = java.util.concurrent.CompletableFuture.supplyAsync {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw ToolProblem("timeout", "OpenCode 控制请求超时，请使用原请求或运行编号查询")
            }
            val result = JSONObject(output.get(2, TimeUnit.SECONDS))
            if (result.has("error") && !result.has("run")) throw ToolProblem("executor_error", directories.hiddenMessage(result.getString("error")))
            return result
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}

/** Registered as a [HarnessPlugin] so the desktop host loads OpenCode without naming it. */
class OpenCodeHarnessFactory : SideHarnessFactory {
    override val id = "opencode"
    override val capabilities = setOf("side-harness")
    override val tools = listOf("opencode")
    override val defaultEnabled = false
    override val exclusiveGroup = "harness"

    override fun create(context: SideHarnessContext): SideHarness = OpenCodeHarness(
        context.data,
        { context.grants() as? OpenCodeSettings ?: error("OpenCode needs host settings that carry its session") },
        { context.enabled("opencode") }, context.privateRoots, context.platform)
}
