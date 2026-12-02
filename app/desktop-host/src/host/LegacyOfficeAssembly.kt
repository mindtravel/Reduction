package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.plugin.standard.cards.tools.CardReadTools

import com.mindtravel.reduction.app.desktophost.work.WorkspaceBusinessResources

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem


import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceMaterialTools

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardToolProvider

import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketToolResources

import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.LegacyWorkAccess

import com.mindtravel.reduction.app.desktophost.work.DesktopWorkspaceProviders

import com.mindtravel.reduction.app.desktophost.work.DesktopWorkspaceToolFactory

import com.mindtravel.reduction.runtime.platform.CompanyPlatform

import com.mindtravel.reduction.logging.diagnostics.Logs

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog

import com.mindtravel.reduction.logging.runtimeadapter.RecordedDiagnostics

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.permissions.WorkspaceOfficeSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceSearchBinding
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.LegacyWorkspaceServices
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceReadTool
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import org.json.JSONObject
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOffice
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence as OrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import java.io.File

/** Desktop composition of one legacy office. Each ticket receives its own tool instances. */
fun openChiefOffice(
    dir: File,
    settings: () -> WorkspaceOfficeSettings,
    gateway: ChatGateway,
    orders: WorkOrders,
    materials: PersonalMaterials,
    ledger: OrderEvidence,
    searchTool: (String, CancelSignal, () -> String) -> WorkspaceSearchBinding?,
    cardSources: CardSources,
    toolPlugins: CompanyToolPlugins,
    protectedRoots: List<File>,
    directoryFactory: (ChiefOffice) -> StaffDirectory,
    cardTool: (WorkspaceOfficeSettings, String, File, Boolean) -> CardTool,
    updateWorkspaceAccess: ((String, String, Boolean) -> Unit)? = null,
    chatAttachments: WorkspaceAttachmentCapture? = null,
    platform: CompanyPlatform,
    alphaXivKey: () -> String,
): ChiefOffice = ChiefOffice(
    dir, settings, gateway, orders, materials, ledger,
    object : LegacyWorkspaceServices {
        override fun ticketStore(directory: File, topics: com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketTopics,
                                 artifacts: (JSONObject) -> com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceArtifactAccess?) =
            ChiefTickets(directory, topics = topics, artifacts = artifacts)
        override fun journal(directory: File) = ManagementJournal(directory)
        override fun context(previewSize: Int, pages: com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages?) = TicketContext(previewSize, pages)
        override fun publishPaper(library: com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary, identifier: String, file: java.nio.file.Path, sha256: String) =
            com.mindtravel.reduction.plugin.tool.search.research.ArxivPaper.approve(library, identifier, file, sha256)
        override fun promptBody(id: String) = com.mindtravel.reduction.plugin.skill.PromptPack.resource(id).body
        override fun promptSource(id: String) = com.mindtravel.reduction.plugin.skill.PromptPack.resource(id).source
        override val diagnostics get() = DiagnosticLog.current?.let { RecordedDiagnostics(it) }
        override fun logMessage(message: String) = Logs.add(message)
        override val configDirectory get() = platform.configDir
        override fun localPath(path: String) = platform.localPath(path)
        override fun openFolder(folder: File) = platform.openFolder(folder)
        override fun discardShellInputs(folder: File) = WorkspaceFileToolProvider.discardInputs(folder)
        override fun workspace(project: String, root: File): LegacyWorkAccess = object : LegacyWorkAccess {
            override val authorization = WorkspaceCardPolicy(platform, project, root, settings, cardSources, protectedRoots)
            override fun factory(resources: TicketToolResources) = DesktopWorkspaceToolFactory(platform) { context, registry ->
                val binding = context.binding
                val edit = lazy { cardTool(resources.settings, project, root, authorization.usePersonalCards) }
                val card = ManagedCardToolProvider(registry, { edit.value }, authorization, context::operationId,
                    { id, snapshot -> if (snapshot == null) resources.removeDelivery(id) else context.delivered(id, snapshot) },
                    resources.reconcileCard, resources.requireAttempt)
                val shell = WorkspaceFileToolProvider.shell(platform, binding.signal, resources.checkShell, binding.protectedRoots, resources.ticketFolder,
                    WorkspaceShellInputs(root, authorization, resources.originals, resources.ticket), authorization::enabled,
                    { args, parent -> context.nested("card", args, parent).execution },
                    resources.mayManageWorkspace, resources.updateWorkspaceAccess, onUnconfirmedStop = resources.unconfirmedShell)
                val research = WorkspaceResearchTools(resources.current, resources.save, resources.ticketFolder,
                    binding.signal, resources.retry, alphaXivKey, resources.prepareResearch)
                val read = WorkspaceReadTool(resources.workspacePage,
                    paper = { id ->
                        if (!resources.paperEnabled()) throw ToolProblem("permission", "本工单没有 arXiv 读取授权")
                        research.paperSource(resources.paperEnabled, id)
                    }, attachment = { name, selector ->
                        if (!authorization.enabled()) throw ToolProblem("permission", "本工单没有卡片附件读取授权")
                        authorization.requireRead(name)
                        edit.value.pdfAttachment(name, selector)
                    }, filePdf = resources.filePdf, defaultReference = "workspace/overview")
                val material = resources.materials
                val materials = WorkspaceMaterialTools(material.readPage, material.readOriginal, material.organize,
                    resources.current, resources.save, material.propose)
                resources.bound(shell, card.plan)
                val reads = CardReadTools({ edit.value.cards }, checkAccess = {
                    binding.checkActive()
                    if (!authorization.enabled()) throw ToolProblem("permission", "当前工作区没有卡片读取授权")
                }, mayRead = { name ->
                    try { authorization.requireRead(name); true } catch (denied: ToolProblem) {
                        if (denied.code != "permission") throw denied
                        false
                    }
                }).tools()
                val business = WorkspaceBusinessResources(reads, research, materials, resources.paperEnabled,
                    resources.discoveryEnabled, material.canRead, material.canOrganize)
                DesktopWorkspaceProviders(card, WorkspaceFileToolProvider(registry, shell, read), business) { catalog ->
                    toolPlugins.registerWorkspaceTools(catalog, binding.signal, searchTool(project, binding.signal, resources.scope), settings)
                }
            }
        }
    },
    toolPlugins, protectedRoots, directoryFactory, updateWorkspaceAccess, chatAttachments,
)

fun LegacyOrderEvidence(runs: AgentRuns, workflow: AgentWorkflow, platform: CompanyPlatform): OrderEvidence =
    OrderEvidence(runs, workflow, platform::localPath)
