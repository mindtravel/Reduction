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
import com.mindtravel.reduction.runtime.api.ToolOperationRetry
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolFactory
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceReadTool
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import com.mindtravel.reduction.runtime.api.card.CardEffect
import java.io.File
import org.json.JSONObject

class WorkspaceResearchSettings(val permits: (String, String) -> Boolean, val alphaKey: () -> String)

fun workspaceToolFactory(
    platform: CompanyPlatform,
    settings: () -> AppSettings,
    cards: CardRepository,
    files: CardFileAccess,
    sources: CardSources,
    researchSettings: WorkspaceResearchSettings? = null,
    /**
     * Opt-in multi-root grant. The current harness leaves this null, so it keeps the one bound
     * root; a beta caller can pass every authorized directory with its own writable flag.
     */
    roots: (() -> List<Pair<java.nio.file.Path, Boolean>>)? = null,
    /** The beta harness keeps its bound root under the runtime state directory. */
    allowBoundOverProtected: Boolean = false,
    /** The desk's to-do tool; null means this host keeps no to-dos, so workers are not offered `todo`. */
    memoTool: ChatTool? = null,
    registerBusiness: (CompanyToolCatalog, CancelSignal) -> Unit
): ToolFactory = DesktopWorkspaceToolFactory(platform) { context, catalog ->
    val binding = context.binding
    val root = File(context.workspace.root).canonicalFile
    val work = binding.executionDirectory.canonicalFile
    val state = binding.stateDirectory.canonicalFile
    val objects = binding.materials.objectDirectory.canonicalFile
    require(!state.toPath().startsWith(work.toPath()) && !work.toPath().startsWith(state.toPath())) {
        "Tool state and execution root must be separate"
    }
    require(!objects.toPath().startsWith(work.toPath())) { "Frozen original objects cannot be inside the execution root" }
    val protectedDirectories = binding.protectedRoots + state + objects
    val policy = WorkspaceCardPolicy(platform, binding.project, root, settings, sources, protectedDirectories,
        roots = roots, allowBoundOverProtected = allowBoundOverProtected, permissions = binding.grants)
    val check = { context.signal.ensureActive(); binding.checkActive(); policy.requireBinding() }
    val atStart = binding.grants()
    val tool by lazy { CardTool(cards, files, settings(), sources, PromptPack, libraryRoot = root) }
    val card = ManagedCardToolProvider(catalog, { tool }, policy, context::operationId, context::delivered, { _, _ -> }, check, PromptPack)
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
    val shell = WorkspaceFileToolProvider.shell(platform, context.signal, {
        check()
        catalog.authorize("shell", JSONObject())
        if (binding.grants() != atStart) throw ToolProblem("permission", "本次 Shell 的工作区授权已变化")
    }, protectedDirectories + root, state, WorkspaceShellInputs(root, policy, originals, selection),
        policy::enabled, { args, diagnostic -> context.nested("card", args, diagnostic).execution },
        workingDirectory = work, environmentVariables = binding.environment,
        shellDefaultTimeoutSeconds = binding.shellDefaultTimeoutSeconds,
        shellMaximumTimeoutSeconds = binding.shellMaximumTimeoutSeconds).also {
        it.processStarted = binding.processStarted
        it.diagnostic = binding.diagnostic
    }
    val pages = WorkspaceSourcePages(root, policy::requireFile, check)
    val read = WorkspaceReadTool(
        workspacePage = { ref, offset -> pages.page(ref, offset) },
        paper = { id ->
            if (!allowed("arxiv_pdf")) throw ToolProblem("permission", "工作区没有论文读取授权")
            val bound = research ?: throw ToolProblem("unavailable", "当前调用缺少论文存档上下文")
            bound.paperSource({ allowed("arxiv_pdf") }, id)
        },
        attachment = { name, selector -> policy.requireRead(name); tool.pdfAttachment(name, selector) },
        filePdf = { ref, inspect -> pages.inspectPdf(ref, inspect) },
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
        WorkspaceSummaries(File(platform.configDir, "workspace-summaries.json"))),
        WorkspaceBusinessResources(cardReads, research = research, paperEnabled = { allowed("arxiv_pdf") },
            discoveryEnabled = { allowed("alphaxiv_discover") },
            organizeEnabled = { allowed("organize_cards") },
            memoTool = memoTool,
            memoEnabled = { binding.grants().permitsTool("todo") })
    ) { registerBusiness(it, context.signal) }
}
