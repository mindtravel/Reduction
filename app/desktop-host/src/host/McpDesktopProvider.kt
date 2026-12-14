package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceCardChannel
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceMountRequest
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceProcessRunner
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceDraftRegistrar
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Desktop credentials never cross the ticket callback. Only a pre-bound read can be dispatched. */
internal class McpDesktopProvider(
    private val paths: McpPaths,
    private val draft: File,
    private val sandbox: () -> WorkspaceSandbox
) {
    private val processes = McpProcessRunner()
    val keys = McpKeyStore(paths.accounts) { isolation(CancelSignal()) }
    private val ready = lazy {
        Files.createDirectories(draft.toPath())
        check(draft.toPath().toRealPath() == draft.toPath())
        (sandbox() as WorkspaceDraftRegistrar).registerDraft(draft)
    }
    @Volatile private var configuration: JSONObject = JSONObject().put("servers", JSONObject())
    @Volatile private var plugins: List<JSONObject> = emptyList()
    val accounts = McpAccounts(::account)

    fun configure(plugins: List<JSONObject>) {
        this.plugins = plugins
        configuration = paths.config(plugins)
    }

    fun installed(id: String): Boolean {
        val declaration = plugins.firstOrNull { it.optString("id") == "mcp-$id" }
            ?.optJSONObject("mcpServer") ?: return false
        return paths.installed(declaration)
    }

    fun server(id: String): JSONObject? = configuration.optJSONObject("servers")?.optJSONObject(id)

    private fun node(): File = paths.node?.takeIf(File::isFile)
        ?: throw ToolProblem("unavailable", "需要安装 Node.js")

    private fun isolation(signal: CancelSignal) {
        ready.value
        check(paths.probe.isFile && paths.probe.readText().trim() == McpPaths.PROBE_VALUE)
        val code = """try{require('node:fs').readFileSync(process.argv[1]);process.exitCode=1}
            catch(e){process.exitCode=['EPERM','EACCES'].includes(e.code)?0:2}"""
        val runner = WorkspaceProcessRunner(sandbox(), {})
        val result = try {
            runner.executeShell("mcp-probe", listOf(WorkspaceMountRequest("/workspace", draft, true)), emptyList(),
                sandbox().commandDirectory(draft), listOf(node().path, "-e", code, paths.probe.path), emptyMap(),
                signal, 30, null, null, { signal.ensureActive() }, null)
        } catch (cancelled: WorkspaceCommandCancelled) {
            throw ToolProblem("unavailable", "账号检查已取消")
        }
        check(result.exitCode == 0 && result.processTreeExited && !result.cancelled && !result.timedOut)
    }

    private fun execute(request: JSONObject, signal: CancelSignal, timeoutMillis: Long): McpProcessResult {
        val input = JSONObject().put("config", configuration).put("request", request)
        val result = processes.run(listOf(node().path, paths.cli.path), paths.home, input, signal, timeoutMillis)
        check(result.processTreeExited) { "MCP process tree has not exited" }
        return result
    }

    private fun account(id: String, action: String, signal: CancelSignal): String {
        val declaration = checkNotNull(server(id)) { "未知插件服务：$id" }
        val account = declaration.optJSONObject("account") ?: return "failed"
        if (account.optString("mode") == "login") isolation(signal)
        val timeout = if (action == "login") 120_000L else 45_000L
        val result = execute(JSONObject().put("action", "account").put("server", id).put("operation", action), signal, timeout)
        if (signal.isCancelled) return "cancelled"
        if (result.timedOut) return if (action == "login") "cancelled" else "offline"
        val state = result.json?.optString("state")?.takeIf { it.isNotBlank() } ?: return "offline"
        return state.takeIf { it in setOf("ready", "offline", "required", "completed", "cancelled", "failed", "changed") } ?: "offline"
    }

    fun read(id: String, method: String, input: JSONObject, signal: CancelSignal): McpReply {
        ready.value
        val generation = accounts.generation(id)
        fun active() {
            signal.ensureActive()
            if (accounts.generation(id) != generation) throw ToolProblem("permission", "账号或授权已改变")
        }
        val result = AtomicReference<McpReply>()
        val failure = AtomicReference<Throwable>()
        val used = AtomicBoolean()
        val channel = WorkspaceCardChannel("mcp-card-" + UUID.randomUUID(), UUID.randomUUID().toString(), null) {
            if (!used.compareAndSet(false, true)) JSONObject().put("ok", false)
            else {
                runCatching {
                    active()
                    result.set(query(id, method, input, signal))
                    active()
                }.onFailure { failure.set(it) }
                JSONObject().put("ok", failure.get() == null)
            }
        }
        val code = """fetch(process.env.REDUCTION_CARD_URL,{method:'POST',redirect:'error',
            body:JSON.stringify({token:process.env.REDUCTION_CARD_TOKEN})})
            .then(r=>r.json()).then(r=>{if(!r.ok)process.exitCode=1})"""
        val runner = WorkspaceProcessRunner(sandbox(), {})
        val command = try {
            runner.executeShell("mcp-query", listOf(WorkspaceMountRequest("/workspace", draft, true)), emptyList(),
                sandbox().commandDirectory(draft), listOf(node().path, "-e", code), emptyMap(), signal, 45,
                null, channel, ::active, null)
        } catch (cancelled: WorkspaceCommandCancelled) {
            signal.ensureActive()
            if (cancelled.result.timedOut) throw ToolProblem("unavailable", "插件查询超时，请检查连接")
            throw ToolProblem("unavailable", "插件查询已取消")
        }
        failure.get()?.let { throw it }
        active()
        val reply = result.get() ?: throw ToolProblem("unavailable", "插件查询失败，请检查连接")
        if (command.exitCode != 0 || command.stdoutTruncated || command.stderrTruncated ||
            command.cancelled || command.timedOut || !command.processTreeExited)
            throw ToolProblem("unavailable", "插件查询失败，请检查连接")
        return reply
    }

    private fun query(id: String, method: String, input: JSONObject, signal: CancelSignal): McpReply {
        val result = execute(JSONObject().put("action", "query").put("server", id)
            .put("method", method).put("arguments", input), signal, 45_000L)
        if (signal.isCancelled) signal.ensureActive()
        if (result.timedOut) throw ToolProblem("unavailable", "服务连接超时，请检查连接")
        val json = result.json
        if (result.exitCode == 0 && json?.optBoolean("ok") == true) {
            val pictures = json.optJSONArray("pictures") ?: JSONArray()
            val received = ChatImage.listFromJson(pictures.toString())
            require(received.size == pictures.length()) { "工具图片不完整或超限，请分批重试" }
            return McpReply(json.optString("text"), received)
        }
        return when (json?.optString("code")) {
            "M03" -> throw ToolProblem("permission", "当前工作区未授权该工具")
            "M06" -> throw ToolProblem("not_configured", "需要填写密钥：请在插件设置中填写服务密钥")
            "M04" -> throw ToolProblem("unavailable", "插件连接失败，请检查服务")
            else -> throw ToolProblem("unavailable", "插件查询失败，登录状态未改变")
        }
    }
}
