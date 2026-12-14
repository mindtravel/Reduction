package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.SearchToolService
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceSearchBinding

/** Same plugin, service selection and revocation checks in conversation and workspace. */
class DesktopSearch(private val integrationConfig: IntegrationConfig, private val settings: () -> AppSettings) {
    fun enabled() = settings().webSearchEnabled

    /** Where a search goes and with which key, as last saved. */
    private class SearchConnection(val endpoint: String, val credential: String, val stamp: String)

    /**
     * Search is one call to the model provider the user already set up. A search service saved on
     * its own takes its place; without one the configured model key and address are used, so there
     * is nothing more to fill in.
     */
    private fun searchConnection(): SearchConnection? {
        val saved = integrationConfig.localApi("search")
        if (saved.credential.isNotBlank()) return SearchConnection(saved.endpoint, saved.credential, "search:" + saved.revision)
        val roles = settings().roleModels
        for (profile in listOf(roles.worker, roles.assistant)) {
            val api = profile.api() ?: continue
            if (api.key.isBlank() || api.baseUrl.isBlank()) continue
            val plugin = installedModelPlugins.firstOrNull { it.id == profile.plugin } ?: continue
            if (plugin.search(api.baseUrl) == null) continue
            return SearchConnection(api.baseUrl, api.key, "model:" + profile.plugin + ":" + api.baseUrl + ":" + api.key.hashCode())
        }
        return null
    }

    private fun workspaceSearchTool(signal: CancelSignal) =
        SearchToolService { query ->
            signal.ensureActive()
            if (!enabled()) throw ToolProblem("permission", "网页搜索已关闭")
            val connection = searchConnection()
                ?: throw ToolProblem("not_configured", "网页搜索用的是模型服务的密钥：请先在设置里配置 DeepSeek 模型密钥")
            val search = installedModelPlugins.firstNotNullOfOrNull { it.search(connection.endpoint) }
                ?: throw ToolProblem("not_configured", "此设备未安装提供网页搜索的模型插件")
            val results = try {
                search.search(connection.credential, query)
            } catch (e: java.io.IOException) {
                throw ToolProblem("network", "网页搜索网络请求失败，请检查连接")
            }
            signal.ensureActive()
            if (!enabled()) throw ToolProblem("permission", "网页搜索已关闭")
            check(searchConnection()?.stamp == connection.stamp) { "搜索服务设置已改变" }
            results
        }

    fun binding(signal: CancelSignal): WorkspaceSearchBinding {
        val service = workspaceSearchTool(signal)
        val plugin = checkNotNull(installedPlugins.find(PluginKind.TOOL, "search") as? ToolPlugin) { "搜索工具插件未安装" }
        val tool = plugin.tools(
            PluginContext(
                signal,
                mapOf(SearchToolService::class.java to service),
            ),
        ).single()
        return object : WorkspaceSearchBinding {
            override val tool = tool
            override val origin = "search"
            override val available = { !signal.isCancelled && enabled() }
        }
    }
}
