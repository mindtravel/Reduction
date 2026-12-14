package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import org.json.JSONObject

/** The MCP part of the user's plugin directory: installed tools are enabled, account actions stay explicit. */
internal class McpPlugins(
    private val mcp: DesktopMcp?,
    private val catalog: () -> Collection<JSONObject>
) {
    private fun entries() = catalog().filter { it.has("mcp") }
    fun configure() { mcp?.configure(catalog().toList()) }
    fun isMcp(id: String) = catalog().any { it.optString("id") == id && it.has("mcp") }
    fun installed(id: String) = mcp?.installed(id.removePrefix("mcp-")) == true
    private fun keyRequired(plugin: JSONObject): Boolean =
        plugin.optJSONObject("mcpServer")?.optJSONObject("key") != null
    fun keyState(plugin: JSONObject): String = when {
        !keyRequired(plugin) -> ""
        mcp?.keyConfigured(plugin.optString("id").removePrefix("mcp-")) == true -> "configured"
        else -> "required"
    }
    fun ready(plugin: JSONObject): Boolean = keyState(plugin) != "required"

    fun key(input: JSONObject): JSONObject {
        val id = input.getString("id")
        val plugin = requireNotNull(catalog().firstOrNull { it.optString("id") == id && it.has("mcp") }) { "未知插件" }
        require(installed(id)) { "插件尚未安装：$id" }
        require(keyRequired(plugin)) { "插件不需要密钥：$id" }
        val server = id.removePrefix("mcp-")
        val action = input.getString("action")
        when (action) {
            "save" -> {
                require(input.keySet() == setOf("id", "action", "key")) { "请填写密钥" }
                val value = input.getString("key")
                require(value.isNotBlank()) { "请填写密钥" }
                requireNotNull(mcp) { "插件密钥不可用" }.saveKey(server, value)
            }
            "clear" -> {
                require(input.keySet() == setOf("id", "action")) { "清除密钥参数无效" }
                requireNotNull(mcp) { "插件密钥不可用" }.clearKey(server)
            }
            else -> error("不支持的操作：$action")
        }
        mcp?.accounts?.invalidate(server)
        return JSONObject().put("configured", mcp?.keyConfigured(server) == true)
    }

    fun account(input: JSONObject): JSONObject {
        val id = input.getString("id")
        val plugin = requireNotNull(catalog().firstOrNull { it.optString("id") == id && it.has("mcp") }) { "未知插件" }
        require(installed(id)) { "插件尚未安装：$id" }
        val mode = plugin.optJSONObject("mcpServer")?.optJSONObject("account")?.optString("mode")
        require(!mode.isNullOrBlank()) { "插件不需要账号：$id" }
        val action = input.getString("action")
        val allowed = when (mode) {
            "login" -> setOf("status", "cancel", "check", "login", "logout")
            "connection" -> setOf("status", "cancel", "check")
            else -> emptySet()
        }
        require(action in allowed) { "不支持的操作：$action" }
        return requireNotNull(mcp?.accounts) { "插件账号不可用" }.action(id.removePrefix("mcp-"), action)
    }

    fun install(id: String) {
        require(isMcp(id)) { "未知 MCP 插件：$id" }
        val installer = requireNotNull(mcp?.installer) { "此平台暂不支持安装 MCP 插件" }
        installer.install(id, catalog().toList())
    }

    fun tools(signal: CancelSignal, interactive: Boolean, guard: (ChatTool) -> ChatTool, permits: (String) -> Boolean): List<ChatTool> {
        val client = mcp ?: return emptyList()
        return entries().flatMap { plugin ->
            val id = plugin.optString("id")
            val methods = plugin.optJSONObject("mcp") ?: return@flatMap emptyList()
            if (!installed(id) || !ready(plugin)) return@flatMap emptyList()
            val names = plugin.getJSONArray("tools")
            (0 until names.length()).map { index ->
                val name = names.getString(index)
                guard(client.tool(id.removePrefix("mcp-"), name, methods.getJSONObject(name), signal, interactive) { permits(name) })
            }
        }
    }

    fun readGroups(): Set<String> {
        if (mcp == null) return emptySet()
        return entries().filter { installed(it.optString("id")) && ready(it) }
            .mapTo(linkedSetOf()) { ToolGroup.id(CapabilityProvider.MCP, CapabilityRisk.READ, it.optString("id").removePrefix("mcp-")) }
    }

    fun closeAccounts() { mcp?.accounts?.close() }
    fun localTurn() { mcp?.accounts?.foreground() }
}
