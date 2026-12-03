package com.mindtravel.reduction.app.desktopsuperagent.host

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

    private fun workspaceSearchTool(signal: CancelSignal) =
        SearchToolService { query ->
            signal.ensureActive()
            val saved = integrationConfig.localApi("search")
            if (saved.credential.isBlank()) throw ToolProblem("not_configured", "请在设置中配置网页搜索服务凭据")
            val search = installedModelPlugins.firstNotNullOfOrNull { it.search(saved.endpoint) }
                ?: throw ToolProblem("not_configured", "此设备未安装提供网页搜索的模型插件")
            val results = search.search(saved.credential, query)
            signal.ensureActive()
            check(integrationConfig.localApi("search").revision == saved.revision) { "搜索服务设置已改变" }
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
