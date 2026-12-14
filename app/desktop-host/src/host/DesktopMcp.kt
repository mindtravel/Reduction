package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import java.io.File

/** Only the installed catalogue selects a method. Model arguments are data, never a command. */
internal class DesktopMcp(
    val installed: (String) -> Boolean,
    val accounts: McpAccounts? = null,
    private val query: (String, String, JSONObject, CancelSignal) -> String
) {
    fun tool(server: String, name: String, item: JSONObject, signal: CancelSignal, interactive: Boolean, allowed: () -> Boolean): ChatTool {
        val fields = item.getJSONObject("inputs")
        val method = item.getString("method")
        return object : ChatTool {
            private val images = ThreadLocal<List<ChatImage>>()
            override fun pictures() = images.get().orEmpty().also { images.remove() }
            private fun deliver(reply: String): String {
                if (!reply.startsWith("RD_MEDIA_V1\n")) return reply
                val packet = JSONObject(reply.substringAfter('\n'))
                val pictures = packet.getJSONArray("images")
                val received = ChatImage.listFromJson(pictures.toString())
                val expected = (0 until pictures.length()).count { index ->
                    val item = pictures.optJSONObject(index) ?: return@count false
                    val type = item.optString("mediaType")
                    val data = item.optString("base64")
                    type in ChatImage.KINDS && data.isNotEmpty() && data.length <= ChatImage.MAX_BASE64_CHARS
                }
                require(pictures.length() <= ChatImage.MAX_PER_MESSAGE && received.size == expected) { "工具图片不完整或超限，请分批重试" }
                images.set(received)
                return packet.getString("text")
            }
            private val album = server == "xhs" && method == "get_feed_detail"
            override val spec = ToolSpec(name, item.getString("description"), buildList {
                fields.keySet().sorted().forEach { add(ToolParam(it, fields.getString(it))) }
                if (album) add(ToolParam("picture_start","从第几张配图开始看，默认 1，每次最多 4 张",required=false))
            })
            override val metadata = CapabilityMetadata(CapabilityRisk.READ,
                setOf(CapabilityResource.PROCESS, CapabilityResource.NETWORK), CapabilityProvider.MCP)
            override fun execute(argumentsJson: String): String {
                images.remove()
                val raw = JSONObject(argumentsJson)
                val input = JSONObject()
                for (key in fields.keySet()) {
                    val value = raw.getString(key)
                    require(value.isNotBlank() && value.length <= 2048)
                    input.put(key, value)
                }
                if (method == "list-mail-messages") input.put("top",3).put("select","id,subject,receivedDateTime")
                if (album && raw.has("picture_start")) {
                    val first = raw.getInt("picture_start")
                    require(first in 1..1000)
                    input.put("picture_start",first)
                }
                val manager = accounts ?: return deliver(query(server,method,input,signal))
                val secured = server in setOf("xhs","outlook")
                val generation = manager.generation(server)
                fun checkAccess() {
                    signal.ensureActive()
                    if (!allowed() || generation != manager.generation(server))
                        throw ToolProblem("permission","插件已停用或账号已改变")
                }
                repeat(2) { attempt ->
                    checkAccess()
                    if (secured) manager.ensure(server,interactive,signal)
                    checkAccess()
                    try {
                        val result = query(server,method,input,signal)
                        checkAccess()
                        manager.mark(server,"ready")
                        return deliver(result)
                    } catch (failure:ToolProblem) {
                        checkAccess()
                        if (failure.code!="login_required") {
                            manager.mark(server,"offline")
                            throw failure
                        }
                        manager.mark(server,"expired")
                        if (!secured || attempt>0) throw failure
                    }
                }
                error("unreachable")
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
            val provider = McpDesktopProvider(home,node,draft,sandbox)
            return DesktopMcp({ server ->
                node.isFile && cli.isFile && File(home,"tool-catalog.json").isFile &&
                    (server != "xhs" || File(home,"xhs/xiaohongshu-mcp-windows-amd64.exe").isFile)
            }, provider.accounts, provider::read)
        }
    }
}
