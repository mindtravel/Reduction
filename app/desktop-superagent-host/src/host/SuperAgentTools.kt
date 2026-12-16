package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceResearchSettings
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins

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
    /** Research tools are enabled by their plugin; a ticket's groups decide who may call them. */
    val researchSettings = WorkspaceResearchSettings({ _, name -> toolPlugins.permits(name) }) {
        integrationConfig.get(IntegrationConfig.ALPHAXIV_KEY)
    }

    private val search = com.mindtravel.reduction.app.desktopcommon.host.DesktopSearch(integrationConfig, settings)

    fun registerNativeTools(catalog: CompanyToolCatalog, signal: CancelSignal, task: ToolTask? = null) {
        toolPlugins.registerWorkspaceTools(catalog, signal, search.binding(signal), settings, task)
    }

}
