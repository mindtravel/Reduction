package com.mindtravel.reduction.app.desktopsuperagent.work

import com.mindtravel.reduction.plugin.standard.cards.tools.CardFileAccess
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardToolProvider
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.api.ToolOperationRetry
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.PdfSource
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolFactory
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceNamedSources
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceReadTool
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.runtime.api.workflow.ShellWorkspace
import com.mindtravel.reduction.runtime.api.workflow.TicketWorkspaceLayout
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellMount
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.api.workflow.ticketWorkspaceLayout
import java.io.File
import java.nio.file.Path
import org.json.JSONObject

class WorkspaceResearchSettings(val permits: (String, String) -> Boolean, val alphaKey: () -> String)

fun workspaceToolFactory(
    platform: CompanyPlatform,
    settings: () -> AppSettings,
    cards: CardRepository,
    files: CardFileAccess,
    sources: CardSources,
    researchSettings: WorkspaceResearchSettings? = null,
    /** The authorized folders a ticket may name; changing this set invalidates the tool binding. */
    roots: () -> List<Pair<java.nio.file.Path, Boolean>> = {
        settings().agentDirectories.filter { it.projectId.isNotBlank() }
            .map { platform.localPath(it.path).toPath() to it.writable }
    },
    /** The desk's to-do tool; null means this host keeps no to-dos, so workers are not offered `todo`. */
    memoTool: ChatTool? = null,
    registerBusiness: (CompanyToolCatalog, CancelSignal, ToolTask?) -> Unit
): ToolFactory = DesktopWorkspaceToolFactory(platform) { context, catalog ->
    val binding = context.binding
    val root = File(context.workspace.root).canonicalFile
    val work = binding.executionDirectory.canonicalFile
    val state = binding.stateDirectory.canonicalFile
    val input = binding.inputDirectory.canonicalFile
    val objects = binding.materials.objectDirectory.canonicalFile
    require(!state.toPath().startsWith(work.toPath()) && !work.toPath().startsWith(state.toPath())) {
        "Tool state and execution root must be separate"
    }
    require(!objects.toPath().startsWith(work.toPath())) { "Frozen original objects cannot be inside the execution root" }
    val protectedDirectories = binding.protectedRoots + state + objects
    // The card, file and read tools open exactly what the Shell mounts: the ticket's named
    // workspaces plus its draft/inputs. The same ticketWorkspaceLayout decides both, so the two
    // routes cannot disagree about which folders a ticket can touch.
    val reachable: () -> List<Pair<Path, Boolean>> = {
        if (binding.main) {
            // The main session reads every authorized folder and none of the application's own
            // directories; its hidden harness root is not one of the person's workspaces.
            settings().agentDirectories
                .filter { it.projectId.isNotBlank() && it.path.isNotBlank() && it.projectId != binding.project }
                .map { platform.localPath(it.path).toPath() to false }
        } else {
            val layout = ticketFileLayout(binding.workspaces(), settings, platform::localPath, work)
            // A ticket with no workspace reads its own draft. The harness's bound root stays readable
            // (it is not one of the person's folders); an authorized folder the ticket did not name
            // does not enter this list.
            val bound = if (binding.workspaces().isEmpty()) listOf(root.toPath() to false) else emptyList()
            bound + (listOf(layout.workspace) + layout.also).map { it.source to it.writable } +
                (work.toPath() to true) + (input.toPath() to false)
        }
    }
    val policy = WorkspaceCardPolicy(platform, binding.project, root, settings, sources, protectedDirectories,
        roots = reachable, bindingRoots = roots, scratchRoots = { listOf(work.toPath(), input.toPath()) },
        allowBoundOverProtected = true, permissions = binding.grants)
    val check = { context.signal.ensureActive(); binding.checkActive(); policy.requireBinding() }
    val tool by lazy { CardTool(cards, files, settings(), sources, PromptPack, libraryRoot = root,
        fileScope = policy::requireFile) }
    val card = ManagedCardToolProvider(catalog, { tool }, policy, context::operationId, context::delivered, { _, _ -> }, check, PromptPack,
        replyKey = { context.binding.replyKey() }, taskTitle = { context.binding.task?.title },
        batchKey = { context.binding.task?.id?.let { CardRepository.taskBatchKey(it) } },
        userAsked = { context.binding.task?.userAsked == true })
    val originals = TaskOriginals(objects, state)
    val selection = binding.materials.snapshot()
    val record = binding.workRecord
    val research = record?.let { workState ->
        WorkspaceResearchTools(workState.current, workState.update, workState.directory, context.signal,
            object : ToolOperationRetry {
                override fun <T> run(operation: () -> T): T { check(); return operation().also { check() } }
            }, { researchSettings?.alphaKey?.invoke().orEmpty() }) {
                throw ToolProblem("invalid_arguments", "请为所选公开主题提供实际检索词和检索深度")
            }
    }
    fun allowed(name: String) = binding.grants().permitsTool(name) &&
        (researchSettings?.permits?.invoke(binding.project, name) != false)
    val sandbox = platform.workspaceSandbox()
    val shell = WorkspaceFileToolProvider.shell(platform, context.signal, {
        context.signal.ensureActive()
        catalog.requireEnabled("shell")
        policy.requireBinding()
    }, protectedDirectories + root, state,
        WorkspaceShellInputs(work, policy, originals, selection, workspaces = binding.workspaces),
        policy::enabled, { args, diagnostic -> context.nested("card", args, diagnostic).execution },
        workingDirectory = work, environmentVariables = binding.environment, sandbox = sandbox,
        stateDirectory = File(platform.configDir, "native-workspace"),
        shellDefaultTimeoutSeconds = binding.shellDefaultTimeoutSeconds,
        inputDirectory = input).also {
        it.processStarted = binding.processStarted
        it.diagnostic = binding.diagnostic
    }
    // The read tool asks the live layout for its root on every call, so a workspace the master adds
    // or revokes mid-ticket applies to the next read rather than a range captured at construction.
    fun pages(): WorkspaceSourcePages {
        val layout = ticketFileLayout(binding.workspaces(), settings, platform::localPath, work)
        val primary = if (binding.workspaces().isEmpty()) root else layout.workspace.source.toFile()
        return WorkspaceSourcePages(primary, policy::requireFile, check)
    }
    // The main session names a workspace the same way it does when dispatching; a worker reads the
    // one ticket layout. Both are the same read tool and the same source pages.
    fun namedPages(): WorkspaceNamedSources? {
        if (!binding.main) return null
        val roots = settings().agentDirectories
            .filter { it.projectId.isNotBlank() && it.path.isNotBlank() && it.projectId != binding.project }
            .map { it.projectId to platform.localPath(it.path) }
        return WorkspaceNamedSources(roots, policy::requireFile, check)
    }
    fun workspacePage(ref: String, offset: Int): JSONObject =
        namedPages()?.page(ref, offset) ?: pages().page(ref, offset)
    fun workspacePdf(ref: String, inspect: (PdfSource) -> ToolExecution): ToolExecution =
        namedPages()?.inspectPdf(ref, inspect) ?: pages().inspectPdf(ref, inspect)
    val read = WorkspaceReadTool(
        workspacePage = { ref, offset -> workspacePage(ref, offset) },
        paper = { id ->
            if (!allowed("arxiv_pdf")) throw ToolProblem("permission", "工作区没有论文读取授权")
            val bound = research ?: throw ToolProblem("unavailable", "当前调用缺少论文存档上下文")
            bound.paperSource({ allowed("arxiv_pdf") }, id)
        },
        attachment = { name, selector -> policy.requireRead(name); tool.pdfAttachment(name, selector) },
        filePdf = { ref, inspect -> workspacePdf(ref, inspect) },
        imageEncoder = com.mindtravel.reduction.platform.desktopcommon.DesktopRasterImageEncoder()
    )
    val cardReads = CardReadTools({ cards }, {
        check()
        if (!policy.enabled(CardEffect.READ)) throw ToolProblem("permission", "当前工作区没有卡片读取授权")
    }) { name ->
        try { policy.requireRead(name); true } catch (denial: ToolProblem) {
            if (denial.code != "permission") throw denial
            false
        }
    }.tools()
    DesktopWorkspaceProviders(card, WorkspaceFileToolProvider(catalog, shell, read,
        WorkspaceSummaries(File(platform.configDir, "workspace-summaries.json")), sandbox),
        WorkspaceBusinessResources(cardReads, research = research, paperEnabled = { allowed("arxiv_pdf") },
            discoveryEnabled = { allowed("alphaxiv_discover") },
            memoTool = memoTool,
            memoEnabled = { binding.grants().permitsTool("todo") },
            settingsGuide = if (binding.main) binding.openSettings?.let { open ->
                com.mindtravel.reduction.app.desktopsuperagent.host.SettingsGuideTool(open)
            } else null)
    ) { current -> registerBusiness(current, context.signal, context.binding.task) }
}

/**
 * The one ticket layout the file and card tools share with the Shell. A ticket that names a
 * folder that is no longer authorized (runtime revocation) falls back to its draft, and the binding
 * check on the authorized set still refuses the attempt.
 */
internal fun ticketFileLayout(
    workspaces: List<String>,
    settings: () -> AppSettings,
    localPath: (String) -> File,
    draft: File,
): TicketWorkspaceLayout {
    val draftShell = ShellWorkspace(draft.toPath(), WorkspacePermission.WRITE)
    return runCatching { ticketWorkspaceLayout(workspaces, ticketWorkspaceMounts(settings(), localPath), draftShell) }
        .getOrElse { TicketWorkspaceLayout(draftShell, emptyList()) }
}

/** The ticket's current primary layout for checks that must fail instead of falling back to the draft. */
internal fun ticketDeliveryLayout(
    workspaces: List<String>,
    settings: AppSettings,
    localPath: (String) -> File,
    draft: File,
): TicketWorkspaceLayout = ticketWorkspaceLayout(
    workspaces,
    ticketWorkspaceMounts(settings, localPath),
    ShellWorkspace(draft.toPath(), WorkspacePermission.WRITE),
)

private fun ticketWorkspaceMounts(settings: AppSettings, localPath: (String) -> File): List<WorkspaceShellMount> =
    settings.agentDirectories
        .filter { it.projectId.isNotBlank() && it.path.isNotBlank() }
        .map { WorkspaceShellMount(localPath(it.path).toPath(), it.access, it.protectGit, name = it.projectId) }
