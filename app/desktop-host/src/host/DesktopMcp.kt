package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.WorkspaceDraftRegistrar
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Only the installed catalogue selects a method. Model arguments are data, never a command. */
internal class DesktopMcp(
    val installed: (String) -> Boolean,
    private val query: (String, String, JSONObject, CancelSignal) -> String
) {
    fun tool(server: String, name: String, item: JSONObject, signal: CancelSignal): ChatTool {
        val fields = item.getJSONObject("inputs")
        val method = item.getString("method")
        return object : ChatTool {
            override val spec = ToolSpec(name, item.getString("description"),
                fields.keySet().sorted().map { ToolParam(it, fields.getString(it)) })
            override val metadata = CapabilityMetadata(CapabilityRisk.READ,
                setOf(CapabilityResource.PROCESS, CapabilityResource.NETWORK), CapabilityProvider.MCP)
            override fun execute(argumentsJson: String): String {
                val raw = JSONObject(argumentsJson)
                val input = JSONObject()
                for (key in fields.keySet()) {
                    val value = raw.getString(key)
                    require(value.isNotBlank() && value.length <= 2048)
                    input.put(key, value)
                }
                if (method == "list-mail-messages") input.put("top",3).put("select","id,subject,receivedDateTime")
                return query(server, method, input, signal)
            }
        }
    }

    companion object {
        fun windows(data: File, sandbox: () -> WorkspaceSandbox): DesktopMcp? {
            if (File.separatorChar != '\\') return null
            val home = File(System.getenv("LOCALAPPDATA") ?: return null, "ReductionMCP")
            val node = File(System.getenv("REDUCTION_NODE") ?: return null)
            val cli = File(home, "mcp.mjs")
            val draft = File(DesktopBetaWorkspace(data).stateDirectory, "work/mcp-queries")
            val ready = lazy {
                Files.createDirectories(draft.toPath())
                check(draft.toPath().toRealPath() == draft.toPath())
                (sandbox() as WorkspaceDraftRegistrar).registerDraft(draft)
            }
            return DesktopMcp({ server ->
                node.isFile && cli.isFile && File(home,"tool-catalog.json").isFile &&
                    (server != "xhs" || File(home,"xhs/xiaohongshu-mcp-windows-amd64.exe").isFile)
            }) { server, method, input, signal ->
                signal.ensureActive()
                ready.value
                val policy = SandboxPolicy(draft, listOf(draft), emptyList(), emptyList(), emptyList(),
                    File(draft,".tmp"), emptyMap(), 35000L)
                val result = sandbox().run(policy, listOf(node.path, cli.path, server, method, input.toString()), signal)
                signal.ensureActive()
                if (result.exitCode != 0 || result.stdoutTruncated || result.stdout.isBlank() ||
                    result.cancelled || result.timedOut || !result.processTreeExited)
                    throw ToolProblem("unavailable", "查询未完成，请检查插件连接和账号登录状态。")
                result.stdout.trim()
            }
        }
    }
}
