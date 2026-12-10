package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.installedModelPlugins
import com.mindtravel.reduction.app.desktopcommon.host.installedPlugins
import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceResearchSettings
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.loading.tool.SearchToolService
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceSearchBinding
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole

/**
 * The worker tool assembly a SuperAgent runtime expects from this desktop: research permissions,
 * the configured web-search binding, and the native/business tools. The desktop host and the
 * delivery benchmark build their runtimes from this one place so workers see the same tools.
 */
class SuperAgentTools(
    private val integrationConfig: IntegrationConfig,
    private val toolPlugins: CompanyToolPlugins,
    private val settings: () -> AppSettings,
) {
    val researchSettings = WorkspaceResearchSettings({ project, name ->
        toolPlugins.permits(name) && (WorkflowPolicy.allows(WorkflowRole.WORKER, name) ||
            WorkflowPolicy.personalProject(project) && WorkflowPolicy.allows(WorkflowRole.PERSONAL, name))
    }) {
        integrationConfig.get(IntegrationConfig.ALPHAXIV_KEY)
    }

    fun registerNativeTools(catalog: CompanyToolCatalog, signal: CancelSignal) {
        toolPlugins.registerWorkspaceTools(catalog, signal, workspaceSearchBinding(signal), settings)
    }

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
        for (profile in listOf(roles.worker, roles.orchestrator, roles.assistant)) {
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
            val connection = searchConnection()
                ?: throw ToolProblem("not_configured", "网页搜索用的是模型服务的密钥：请先在设置里配置 DeepSeek 模型密钥")
            val search = installedModelPlugins.firstNotNullOfOrNull { it.search(connection.endpoint) }
                ?: throw ToolProblem("not_configured", "此设备未安装提供网页搜索的模型插件")
            val results = search.search(connection.credential, query)
            signal.ensureActive()
            check(searchConnection()?.stamp == connection.stamp) { "搜索服务设置已改变" }
            results
        }

    private fun workspaceSearchBinding(signal: CancelSignal): WorkspaceSearchBinding {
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
            override val origin = "deepseek"
            override val available = { !signal.isCancelled }
        }
    }
}
