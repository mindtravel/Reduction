package com.mindtravel.reduction.app.desktopsuperagent.work

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRunner
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRunnerFactory
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceProcessRunner

import com.mindtravel.reduction.app.desktopsuperagent.host.registerWorkspaceBusiness
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolBinding
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import com.mindtravel.reduction.runtime.tool.ToolContext
import com.mindtravel.reduction.runtime.tool.ToolFactory
import com.mindtravel.reduction.runtime.tool.ToolProvider
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

class DesktopWorkspaceProviders(
    val card: ToolProvider,
    val files: ToolProvider,
    val resources: WorkspaceBusinessResources,
    val registerBusiness: (WorkspaceToolCatalog) -> Unit
)

/** Each binding gets fresh implementations and one authority for model, nested and retained tool calls. */
class DesktopWorkspaceToolFactory(
    private val platform: CompanyPlatform,
    private val install: (ToolContext, WorkspaceToolCatalog) -> DesktopWorkspaceProviders
) : ToolFactory {
    override fun create(binding: ToolBinding): ToolCatalog {
        val context = ToolContext(binding, platform)
        val grant = binding.ticketGrant
        val catalog = WorkspaceTools(binding.grants, {
            binding.signal.ensureActive()
            binding.checkActive()
        }, grant ?: { com.mindtravel.reduction.runtime.permissions.TicketGrant.legacy(binding.grants()) }, binding.main,
            live = grant?.let { current -> { binding.signal.ensureActive(); current() } })
        val installed = install(context, catalog)
        val business = ToolProvider {
            val previous = catalog.toolNames.toSet()
            registerWorkspaceBusiness(catalog, installed.resources, installed.registerBusiness)
            catalog.toolNames.filter { it !in previous }.mapNotNull(catalog::tool)
        }
        return ToolRegistry(context, listOf(installed.card, installed.files, business), catalog)
    }
}

fun workspaceCommandRunner(platform: CompanyPlatform) = WorkspaceCommandRunnerFactory { result, transport ->
    val runner = WorkspaceProcessRunner(platform.workspaceSandbox(), result, transport)
    WorkspaceCommandRunner(runner::execute)
}
