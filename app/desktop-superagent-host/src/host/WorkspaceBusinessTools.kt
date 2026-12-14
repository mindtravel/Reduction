package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.installedPlugins
import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceBusinessResources
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.SearchToolService
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceMaterialTools
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceSearchBinding
import com.mindtravel.reduction.runtime.permissions.WorkspaceOfficeSettings
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin

/** Business tools supplied by the desktop to any workspace execution engine. */
internal fun CompanyToolPlugins.registerWorkspaceTools(
    catalog: CompanyToolCatalog,
    signal: CancelSignal,
    search: WorkspaceSearchBinding?,
    settings: () -> WorkspaceOfficeSettings,
) {
    if (search != null) {
        catalog.registerHostedTool(search.tool, search.origin, repeatable = true) {
            settings().webSearchEnabled && permits("web_search") && search.available()
        }
    } else {
        val service = SearchToolService { throw ToolProblem("not_configured", "请配置网页搜索服务") }
        for (plugin in installedPlugins.of(ToolPlugin::class.java).filter { it.id == "search" }) {
            for (tool in plugin.tools(PluginContext(signal, mapOf(SearchToolService::class.java to service)))) {
                catalog.registerHostedTool(tool, "search", repeatable = true) {
                    settings().webSearchEnabled && permits("web_search")
                }
            }
        }
    }
    for (plugin in installedPlugins.of(ToolPlugin::class.java).filter { it.id == "calculator" }) {
        for (tool in plugin.tools(PluginContext(signal))) {
            catalog.registerHostedTool(tool, plugin.id, repeatable = true) { settings().calculatorEnabled }
        }
    }
    for (plugin in installedPlugins.of(ToolPlugin::class.java).filter { it.id == "github" }) {
        for (tool in plugin.tools(PluginContext(signal))) {
            catalog.registerHostedTool(tool, plugin.id, repeatable = true) { settings().webSearchEnabled && permits(tool.spec.name) }
        }
    }
    registerNativeTools(catalog, signal)
    for (entry in packages.installed().filter { it.kind == "tool" }) {
        for (tool in packages.tools(listOf(entry))) {
            catalog.registerHostedTool(tool, entry.id, repeatable = true) { packages.isCurrent(entry) }
        }
    }
}

/** Both desktop engines install the same business declarations. Missing inputs are reported only when called. */
internal fun registerWorkspaceBusiness(
    catalog: WorkspaceToolCatalog, resources: WorkspaceBusinessResources, registerPlugins: (WorkspaceToolCatalog) -> Unit
) {
    fun unbound(spec: ToolSpec, origin: String, enabled: () -> Boolean, reason: String,
                metadata: CapabilityMetadata = CapabilityMetadata()) {
        catalog.register(spec, origin, enabled, effect = { WorkspaceToolEffect.REPEATABLE }, metadata = metadata) {
            throw ToolProblem("unavailable", reason)
        }
    }
    val reads = resources.cardReads.associateBy { it.spec.name }
    require(reads.size == resources.cardReads.size && reads.keys.all { it in CardReadTools.names })
    for (spec in listOf(CardReadTools.searchSpec, CardReadTools.readSpec)) {
        val tool = reads[spec.name]
        if (tool == null) unbound(spec, "cards", { true }, "本次工作区没有绑定卡库",
            CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.CARD,
                resources = setOf(CapabilityResource.PATHS)))
        else catalog.register(tool, "cards", effect = { WorkspaceToolEffect.REPEATABLE })
    }

    val research = resources.research
    if (research != null) research.register(catalog, resources.paperEnabled, resources.discoveryEnabled)
    else {
        unbound(WorkspaceResearchTools.paperSpec, "arxiv", resources.paperEnabled, "当前调用缺少论文存档上下文",
            CapabilityMetadata(risk = CapabilityRisk.READ, resources = setOf(CapabilityResource.NETWORK)))
        unbound(WorkspaceResearchTools.discoverySpec, "alphaxiv", resources.discoveryEnabled, "当前调用缺少研究主题上下文",
            CapabilityMetadata(risk = CapabilityRisk.READ, resources = setOf(CapabilityResource.NETWORK)))
    }
    val materials = resources.materials
    if (materials != null) materials.register(catalog, resources.organizeEnabled)
    else unbound(WorkspaceMaterialTools.organizeSpec, "builtin", resources.organizeEnabled, "当前调用缺少卡片整理上下文",
        CapabilityMetadata(provider = CapabilityProvider.CARD, resources = setOf(CapabilityResource.PATHS)))
    // A host that keeps to-dos hands workers the one shared MemoStore tool. Writes are not safe to
    // repeat and must settle through a receipt; listing the list is repeatable.
    resources.memoTool?.let { memo ->
        // The desk hands this tool with the worker role, so it belongs to the harness group.
        val declared = object : ChatTool by memo {
            override val metadata = memo.metadata.copy(provider = CapabilityProvider.HARNESS)
        }
        catalog.register(declared, "tasks", effect = { arguments ->
            if (arguments.optString("action").trim() == "list") WorkspaceToolEffect.REPEATABLE
            else WorkspaceToolEffect(needsReconciliation = true)
        }, enabled = resources.memoEnabled)
    }
    registerPlugins(catalog)
}
