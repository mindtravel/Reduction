package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import java.io.File

internal data class McpReply(val text: String, val pictures: List<ChatImage> = emptyList())

/** Only the installed catalogue selects a method. Model arguments are data, never a command. */
internal class DesktopMcp(
    private val installCheck: (String) -> Boolean,
    val accounts: McpAccounts? = null,
    private val query: (String, String, JSONObject, CancelSignal) -> McpReply,
    private val requiresAccount: (String) -> Boolean = { false },
    val keys: McpKeyStore? = null,
    private val onCatalog: ((List<JSONObject>) -> Unit)? = null,
    val installer: McpInstaller? = null
) {
    private var catalog: List<JSONObject> = emptyList()

    fun configure(plugins: List<JSONObject>) {
        catalog = plugins
        onCatalog?.invoke(plugins)
    }

    fun installed(server: String): Boolean = installCheck(server)
    fun declarations(): List<JSONObject> = catalog
    fun requiresAccount(server: String): Boolean = requiresAccount.invoke(server)
    fun keyConfigured(server: String): Boolean = keys?.configured(server) == true
    fun saveKey(server: String, value: String) { requireNotNull(keys) { "插件密钥不可用" }.save(server, value) }
    fun clearKey(server: String) { requireNotNull(keys) { "插件密钥不可用" }.clear(server) }

    fun tool(server: String, name: String, item: JSONObject, signal: CancelSignal, interactive: Boolean, allowed: () -> Boolean): ChatTool {
        val fields = item.getJSONObject("inputs")
        val method = item.getString("method")
        val optional = Strings(item.optJSONArray("optional"))
        val integers = Strings(item.optJSONArray("integers"))
        return object : ChatTool {
            override val spec = ToolSpec(name, item.getString("description"), fields.keySet().sorted().map { key ->
                ToolParam(key, fields.getString(key), required = key !in optional,
                    jsonType = if (key in integers) JsonType.Integer else JsonType.Text)
            })
            override val metadata = CapabilityMetadata(CapabilityRisk.READ,
                setOf(CapabilityResource.PROCESS, CapabilityResource.NETWORK), CapabilityProvider.MCP)
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val raw = JSONObject(argumentsJson)
                val input = JSONObject()
                for (key in fields.keySet()) {
                    if (!raw.has(key) || raw.isNull(key)) {
                        require(key in optional) { "缺少参数：$key" }
                        continue
                    }
                    if (key in integers) {
                        val value = raw.getInt(key)
                        require(value > 0) { "参数超出范围：$key" }
                        input.put(key, value)
                    } else {
                        val value = raw.getString(key)
                        require(value.isNotBlank() && value.length <= 2048)
                        input.put(key, value)
                    }
                }
                val declaration = catalog.firstOrNull { it.optString("id") == "mcp-$server" }
                if (declaration?.optJSONObject("mcpServer")?.optJSONObject("key") != null && !keyConfigured(server))
                    throw ToolProblem("not_configured", "需要填写密钥：请在插件设置中填写服务密钥")
                val manager = accounts ?: return deliver(query(server, method, input, signal))
                val secured = requiresAccount(server)
                val generation = manager.generation(server)
                fun checkAccess() {
                    signal.ensureActive()
                    if (!allowed() || generation != manager.generation(server))
                        throw ToolProblem("permission", "插件不可用或账号已改变")
                }
                checkAccess()
                if (secured) manager.ensure(server, interactive, signal)
                checkAccess()
                val reply = query(server, method, input, signal)
                checkAccess()
                return deliver(reply)
            }
            private fun deliver(reply: McpReply): ToolExecution {
                val pictures = reply.pictures
                require(pictures.size == ChatImage.listFromJson(
                    org.json.JSONArray(pictures.map { JSONObject().put("name", it.name)
                        .put("mediaType", it.mediaType).put("base64", it.base64) }).toString()).size) {
                    "工具图片不完整或超限，请分批重试"
                }
                return ToolExecution(reply.text, pictures = pictures)
            }
        }
    }

    private fun Strings(array: org.json.JSONArray?): Set<String> =
        if (array == null) emptySet() else (0 until array.length()).map { array.getString(it) }.toSet()

    companion object {
        fun windows(data: File, sandbox: () -> WorkspaceSandbox): DesktopMcp? {
            if (File.separatorChar != '\\') return null
            val paths = McpPaths.windows() ?: return null
            val draft = File(DesktopBetaWorkspace(data).stateDirectory, "work/mcp-queries")
            val provider = McpDesktopProvider(paths, draft, sandbox)
            return DesktopMcp(
                installCheck = provider::installed,
                accounts = provider.accounts,
                query = provider::read,
                requiresAccount = { server -> provider.server(server)?.optJSONObject("account")?.optString("mode") == "login" },
                keys = provider.keys,
                onCatalog = provider::configure,
                installer = McpInstaller(paths)
            )
        }
    }
}
