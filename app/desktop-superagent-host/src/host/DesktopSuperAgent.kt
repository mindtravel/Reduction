package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBuiltinWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPersonalWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopStartupTiming
import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceCommandRunner
import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceResearchSettings

import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceRepository
import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceToolFactory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.TicketFolderGrant
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.TicketGrantStore
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import com.mindtravel.reduction.runtime.permissions.workspaceDirectories

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles

import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog


import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.app.desktopsuperagent.superagent.desktopCommandAccess
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryAccess
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryDesktop
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryRoute
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryScope
import com.mindtravel.reduction.app.desktopsuperagent.superagent.RequestAttachments
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceQuestions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceRequestGuard
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaces
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentConversationDelivery
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentRuntimeHttpHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentRuntimeServicesHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopSuperAgentWorkspaceHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.HostFailures

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.SuperAgentWorkspaceHost
import com.mindtravel.reduction.runtime.api.workflow.FolderTaskFacts
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.app.desktopsuperagent.host.WorkspaceResultRouting
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsAuthority
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.inputLine
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ManagementApi
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantSubmission
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantToolsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceChoice
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestReference
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.SendRequestTool
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.submitAssistant
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.superAgentResultRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantTools as WorkspaceAssistantTools
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.TextLimits
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.text.Collator
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * The prompt one session receives: the beta master's own text for the orchestrator, otherwise the
 * composed prompt with the harness's optional worker suffix (the beta card-delivery rule).
 */
internal fun composedSessionPrompt(
    role: SessionRole,
    master: (() -> String)?,
    composed: () -> String,
    workerSuffix: String?,
): String {
    if (role == SessionRole.orchestrator && master != null) return master.invoke()
    val base = composed()
    return if (role != SessionRole.orchestrator && !workerSuffix.isNullOrBlank()) base + "\n\n" + workerSuffix else base
}

/**
 * The command mounts a workspace hands its executor. A multi-root harness (beta) reaches every
 * authorized folder with its own writable flag; a single-root harness keeps only its bound root.
 */
internal fun workspaceCommandMounts(
    multiRoot: Boolean,
    authorized: List<WorkspaceAccess>,
    boundRoot: File,
    boundWritable: Boolean,
): List<WorkspaceCommandMount> =
    if (multiRoot) authorized.map { WorkspaceCommandMount(File(it.root), it.writable) }
    else listOf(WorkspaceCommandMount(boundRoot, boundWritable))

/** Every host operation takes the device gate before the settings gate. */
internal class PeerSettingsGate(
    private val peer: DesktopPeerAuthority,
    private val settingsLock: Any
) {
    fun <T> withCurrent(action: (String?) -> T): T =
        peer.withCurrent { phone -> synchronized(settingsLock) { action(phone) } }
}

/** Actual Desktop assembly. No old Orchestrator office, task ledger or execution scheduler is constructed here. */
internal class DesktopSuperAgent(
    private val data: File,
    private val config: File,
    private val savedSettings: () -> AppSettings,
    private val settingsLock: Any,
    private val originals: PersonalStore,
    private val personalCards: CardRepository,
    private val privacy: PublicCardPrivacy,
    private val gateway: ChatGateway,
    private val cardSources: CardSources,
    private val diagnostics: DiagnosticLog,
    private val conversation: () -> Conversation,
    private val history: () -> HistoryRepository,
    private val peer: DesktopPeerAuthority,
    private val warning: (String) -> Unit,
    private val platform: CompanyPlatform,
    private val researchSettings: WorkspaceResearchSettings? = null,
    private val registerNativeTools: (CompanyToolCatalog, CancelSignal) -> Unit = { _, _ -> },
    private val tasksChanged: () -> Unit = {},
    /** What the assistant has asked a workspace and is waiting to hear. Tests inject a short limit. */
    private val questions: WorkspaceQuestions = WorkspaceQuestions(),
    /** The synthetic workspace this harness adds, if any. The personal harness is the default. */
    private val builtinWorkspace: DesktopBuiltinWorkspace = DesktopPersonalWorkspace(data),
    /** One binding's runtime state directory; the default keeps the historical per-workspace layout. */
    private val stateDirectories: (String) -> File = { identity ->
        File(File(data, "native-runtime/superagent-workspaces"), identity)
    },
    /** A harness-level tool narrowing, applied to every workspace's sessions. */
    private val wrapTools: (SessionInfo, HarnessTools) -> HarnessTools = { _, tools -> tools },
    /** The beta master's own prompt, replacing the composed one for the orchestrator only. */
    private val masterPrompt: (() -> String)? = null,
    /** Extra text appended to every non-orchestrator session prompt; beta's worker delivery rule. */
    private val workerPromptSuffix: String? = null,
    /** The beta harness's one standing conversation relay; null leaves the old harness unchanged. */
    private val standing: BetaConversationRelay? = null,
    /** The desk's one to-do tool, shared with the desktop so its program card follows every write. */
    private val memoTool: ChatTool? = null,
) : SuperAgentWorkspaceHost, FolderTaskFacts {
    private val io = Executors.newCachedThreadPool { task -> java.lang.Thread(task, "superagent-desktop-io").apply { isDaemon = true } }
    private val peerSettings = PeerSettingsGate(peer, settingsLock)
    private val timer = Executors.newSingleThreadScheduledExecutor { task -> java.lang.Thread(task, "superagent-delivery").apply { isDaemon = true } }
    private val contexts = ConcurrentHashMap<WorkspaceRuntime, Context>()
    private val active = ConcurrentHashMap<String, DesktopWorkspaceBinding>()
    private val panelRuntimeLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val closed = AtomicBoolean()
    private val refreshLock = Any()
    private val bindingLock = Any()
    private val bindingJournal = DesktopWorkspaceRegistry(File(data, "native-runtime/workspace-bindings.sqlite3"))
    private val manager = DesktopWorkspaces(File(data, "native-runtime"), ::createHost,
        { SuperAgentSettings(sources = mapOf("assistant" to SourceInstance(true, emptyMap())),
            policy = PolicyConfig(sources = mapOf("assistant" to SourcePolicy(allowed = listOf(AllowedSender("person")))))) }, io,
        stateDirectories)
    private val resultRouting = WorkspaceResultRouting(manager::read,
        mapOf(WorkspaceAssistantTools.HARNESS_ID to manager::readReference))
    private val workspaceSummaries = WorkspaceSummaries(File(config, "workspace-summaries.json"))
    private val requestAttachments = RequestAttachments(File(data, "request-attachments"))
    /** One host-owned authorization sidecar per ticket; no second copy lives in the engine Ticket. */
    private val ticketGrants = TicketGrantStore(File(data, "native-runtime/ticket-grants.json"))
    /** Tickets created after this build started get a fresh allow-list; older ones keep the old gate. */
    private val grantsInstalledAt = java.time.Instant.now()

    private fun settings() = builtinWorkspace.effectiveSettings(savedSettings())
    internal fun assistantAccess(snapshot: AppSettings = savedSettings()) =
        AssistantWorkspaceAccess.resolve(builtinWorkspace.effectiveSettings(snapshot), ::scope)
    internal fun cardGrant(project: String, snapshot: AppSettings = savedSettings()) =
        WorkflowPolicy.cardGrant(project, builtinWorkspace.defaultGrant(project, snapshot))

    // Settings changes and delivery events wake work directly. Keep a slower recovery pass for missed events.
    init { timer.scheduleWithFixedDelay({ runCatching {
        DesktopStartupTiming.measure("periodicRefresh") { refresh() }
        DesktopStartupTiming.measure("periodicWake") { wake() }
    }.onFailure { warning("工作区刷新失败：" + it.javaClass.simpleName) } }, 30, 30, TimeUnit.SECONDS) }
    // Delivery and tool authorization can enter from a personal-library transaction.
    // Always acquire that transaction before the registration lock.
    private fun <T> withBindingSnapshot(action: (AppSettings, String) -> T): T = originals.transaction {
        synchronized(bindingLock) { action(savedSettings(), libraryId.value) }
    }

    private fun binding(project: String): DesktopWorkspaceBinding =
        withBindingSnapshot { settings, library -> resolveBinding(project, settings, library) }

    private fun resolveBinding(project: String, current: AppSettings, library: String): DesktopWorkspaceBinding {
        builtinWorkspace.prepare(project, current)
        val effective = builtinWorkspace.effectiveSettings(current)
        val directory = requireNotNull(effective.agentDirectories.singleOrNull { it.projectId == project }) { "工作区未绑定" }
        val root = platform.localPath(directory.path).canonicalFile
        require(root.isDirectory) { "工作区目录不可用" }
        val grant = cardGrant(project, current)
        val fileKey = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java).fileKey()?.toString().orEmpty()
        val legacyFingerprint = key("superagent-workspace-v1", library, project, root.path, fileKey, directory.writable.toString(),
            grant.personal.toString(), grant.personal.toString(), grant.card.sorted().joinToString(","),
            grant.cardNames?.let { JSONArray(it.sorted()).toString() } ?: "all", grant.denyTools.sorted().joinToString(","))
        val access=requireNotNull(WorkspaceAccess.read(project,effective,platform::localPath))
        val fingerprint=key(legacyFingerprint,JSONArray(access.excluded).toString())
        val registered=bindingJournal.resolve(library,project,root,fingerprint,legacyFingerprint)
        return DesktopWorkspaceBinding(project,registered.workspace,root,library,registered.authorizationId,registered.stateDirectoryName)
    }
    /**
     * A folder the person sees but that has no runtime of its own belongs to no per-folder task
     * store: only the harness's hidden global runtime carries tasks. Such a folder has no scope.
     */
    private fun folderOnly(project: String): Boolean {
        // Read the folder list only when this harness actually hides a global workspace. A
        // harness that lists its folders (the old one) answers "no" without touching settings,
        // so [scope] keeps the single settings read inside the binding snapshot.
        if (builtinWorkspace.listed || project == builtinWorkspace.id) return false
        val settings = savedSettings()
        return project in builtinWorkspace.listedProjects(settings) &&
            project !in builtinWorkspace.managedProjects(settings)
    }

    override fun scope(project: String): String =
        if (folderOnly(project)) "" else runCatching { binding(project).authorizationId }.getOrDefault("")
    private fun checkBinding(expected: DesktopWorkspaceBinding) {
        check(!closed.get() && binding(expected.project) == expected) { "工作区、卡库或授权已变化" }
    }
    private fun createHost(reference: AssistantWorkspaceRef): DesktopSuperAgentWorkspaceHost {
        val binding = binding(reference.id)
        require(binding.workspace == reference) { "工作区绑定已变化" }
        // Every workspace reads and writes through the one personal library; grants limit what it may do.
        val cards = personalCards
        val protectedRoots = builtinWorkspace.protectedRoots(data, config)
        val roots: (() -> List<Pair<Path, Boolean>>)? = if (builtinWorkspace.multiRoot) {
            { WorkspaceAccess.readAll(settings(), platform::localPath).map { Path.of(it.root) to it.writable } }
        } else null
        val repository = DesktopWorkspaceRepository(platform, binding.project, binding.root, ::settings,
            { cardGrant(binding.project) }, cards, cardSources, protectedRoots,
            roots = roots, allowBoundOverProtected = builtinWorkspace.allowBoundOverProtected)
        val factory = workspaceToolFactory(platform, ::settings, cards,
            CardFiles(platform, cards, File(data, "exports"), privacy),
            cardSources, researchSettings, roots = roots,
            allowBoundOverProtected = builtinWorkspace.allowBoundOverProtected,
            memoTool = memoTool,
            registerBusiness = registerNativeTools)
        val contextsForLogs = ConcurrentHashMap<String, DiagnosticSpan>()
        fun diagnostic(info: SessionInfo?) = contextsForLogs.computeIfAbsent(info?.id ?: "workspace") {
            diagnostics.span("superagent-" + key(binding.libraryId, reference.id, reference.bindingId, it),
                "workspace", JSONObject().put("workspaceId", reference.id).put("workspaceBinding", reference.bindingId).putOpt("sessionId", info?.id))
        }
        val ingress = object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                                   accept: (PersistedAssistantMessage) -> T): T {
                checkBinding(binding); require(workspace == binding.workspace)
                return originals.transaction {
                    require(libraryId.value == reference.libraryId && reference.conversationId == DesktopSuperAgentWorkspaceHost.CONVERSATION)
                    val saved = requireNotNull(message(MessageId(reference.messageId))) { "原消息不存在" }
                    require(saved.role == "user") { "只能提交已保存的用户原消息" }
                    accept(PersistedAssistantMessage(reference, AssistantMessageRole.USER, "person", saved.at, saved.content,
                        saved.attachments.map { AssistantOriginal(it.id.value, it.filename, it.mediaType, it.content.value) }))
                }
            }
        }
        lateinit var host: DesktopSuperAgentWorkspaceHost
        var answerThreadLookup: ((AssistantMessageRef) -> String?)? = null
        host = DesktopSuperAgentWorkspaceHost(binding, ::settings, { cardGrant(binding.project) }, ::checkBinding,
            originals, ingress, gateway, platform, workspaceCommandRunner(platform), WorkspaceChatAttachments(originals), repository, factory, protectedRoots,
            conversation = { runtime ->
                val context = Context(runtime, host)
                check(contexts.putIfAbsent(runtime, context) == null)
                answerThreadLookup = { reference -> context.delivery.originalThread(reference) }
                standing?.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
                context.channel
            },
            prompt = { runtime, info ->
                composedSessionPrompt(info.role, masterPrompt,
                    { contexts.getValue(runtime).services.systemPrompt(info) }, workerPromptSuffix)
            },
            orchestrationTools = { runtime, info, signal -> contexts.getValue(runtime).services.tools(info, signal) },
            commandAccess = { runtime, _ ->
                checkBinding(binding)
                val saved = runtime.store.settings().executor
                val root = if (saved.directory.isEmpty()) File(runtime.config.stateDirectory, "work") else host.executionDirectory(saved.directory)
                check(root.isDirectory)
                if (!builtinWorkspace.allowBoundOverProtected)
                    require(!binding.root.toPath().startsWith(data.canonicalFile.toPath()) && !binding.root.toPath().startsWith(config.canonicalFile.toPath()))
                val authorized = WorkspaceAccess.readAll(settings(), platform::localPath)
                val directoryAccess = authorized.singleOrNull { it.root == binding.root.canonicalPath }
                    ?: requireNotNull(WorkspaceAccess.read(binding.project, settings(), platform::localPath))
                // The personal harness still exposes only its bound root to commands; the beta
                // harness opts into every authorized root with its own writable flag.
                val workspaceMounts = workspaceCommandMounts(builtinWorkspace.multiRoot, authorized,
                    binding.root, directoryAccess.writable)
                val protectedPaths = builtinWorkspace.protectedRoots(data, config) + directoryAccess.excluded.map(::File)
                // The Windows launcher keeps its private staging under the application's own state
                // directory, never in the system temp directory a broad authorization may mount.
                desktopCommandAccess(workspaceMounts, root, protectedPaths,
                    if (platform.windows) File(data, "native-runtime/command-staging") else null) {
                    checkBinding(binding)
                }
            },
            io = io, workerEnvironment = emptyMap(), jobs = null, children = null,
            diagnostic = { diagnostic(it) },
            observation = { info, type, value ->
                diagnostic(info).event("workspace." + type, value)
                // Acceptance is the moment the host grants the ticket its one authorization.
                if (type == "ticket.created") {
                    value.optJSONObject("data")?.optString("ticketId")?.takeIf { it.isNotEmpty() }?.let { id ->
                        ticketGrants.ensure(id) { deriveTicketGrant(binding.project) }
                    }
                }
                tasksChanged()
            },
            validateImText = TextLimits::checkedImText, enableShellJobs = true, enableSubagents = true,
            requestAttachments = requestAttachments,
            questions = questions,
            requestTool = { reference, readFile -> workspaceSendRequest(binding, reference, readFile) },
            cardExists = { name -> cards.findCards(name).any { it.name == name } },
            threadOfAnswer = { reference -> answerThreadLookup?.invoke(reference) },
            wrapTools = wrapTools,
            hostCause = { sentence -> standing?.expectHostCause(sentence) },
            hostNotice = { sentence -> standing?.deliverHostCause(sentence) },
            // Only the beta workspace makes the main session read-only; the legacy office keeps its shell.
            ticketGrantFor = if (!builtinWorkspace.multiRoot) null else { ticket -> ticketGrant(binding, ticket) })
        return host
    }

    /**
     * The one authorization a session runs under. The main session gets the read-only view; a
     * worker gets the grant persisted when its ticket was accepted, or the migration derivation
     * for a ticket created before this build.
     */
    private fun ticketGrant(binding: DesktopWorkspaceBinding, ticket: Ticket?): TicketGrant {
        if (ticket == null) {
            val snapshot = settings()
            return TicketGrant.readOnly(cardGrant(binding.project, snapshot), ticketFolders(binding.project, snapshot))
        }
        return ticketGrants.ensure(ticket.id) {
            // A ticket created before this build has no grant; derive it once with the old gate.
            if (createdBeforeInstalled(ticket.createdAt)) legacyTicketGrant(binding.project)
            else deriveTicketGrant(binding.project)
        }
    }

    private fun createdBeforeInstalled(at: String): Boolean =
        runCatching { java.time.Instant.parse(at).isBefore(grantsInstalledAt) }.getOrDefault(false)

    private fun ticketFolders(project: String, snapshot: AppSettings): List<TicketFolderGrant> {
        // The beta workspace sees every authorized folder; the legacy office sees its bound tree.
        val directories = if (builtinWorkspace.multiRoot) snapshot.agentDirectories else runCatching {
            workspaceDirectories(
                requireNotNull(snapshot.agentDirectories.singleOrNull { it.projectId == project }) { "工作区未绑定" }.path,
                snapshot.agentDirectories
            )
        }.getOrElse { snapshot.agentDirectories.filter { it.projectId == project } }
        return directories.distinctBy { it.path.replace('\\', '/').trimEnd('/').lowercase() }
            .map { TicketFolderGrant(it.path, it.writable && it.hasWriteFlag) }
    }

    /** Newly accepted tickets get an explicit capability allow-list. */
    private fun deriveTicketGrant(project: String): TicketGrant {
        val snapshot = settings()
        val workspace = cardGrant(project, snapshot)
        return TicketGrant(
            folders = ticketFolders(project, snapshot),
            workspace = workspace,
            capabilities = TicketGrant.freshCapabilities(project, workspace.personal),
            network = snapshot.webSearchEnabled,
            irreversible = com.mindtravel.reduction.runtime.permissions.TicketConfirmation.FORBIDDEN
        )
    }

    /** Old tickets had no capability list, so this keeps the old workspace/tool gate exactly. */
    private fun legacyTicketGrant(project: String): TicketGrant {
        val snapshot = settings()
        val workspace = cardGrant(project, snapshot)
        return TicketGrant.legacy(workspace, ticketFolders(project, snapshot), network = snapshot.webSearchEnabled)
    }

    private inner class Context(val runtime: WorkspaceRuntime, val host: DesktopSuperAgentWorkspaceHost) {
        val binding = host.binding
        val pumping = AtomicBoolean()
        @Volatile var ready = false
        private val entries = Any()
        private var calls = 0
        private var retiring = false
        private val drained = CompletableFuture<Unit>()
        private var closeAttempt: CompletableFuture<Unit>? = null
        private val confirmationHealth = runtime.board.claim("assistant-confirmations")
        private val lifecycleTrace = diagnostics.span(
            "superagent-lifecycle-" + key(binding.libraryId, binding.workspace.id, binding.workspace.bindingId),
            "workspace.lifecycle", JSONObject().put("workspaceId", binding.workspace.id)
                .put("workspaceBinding", binding.workspace.bindingId))

        fun traceLifecycle(action: String, state: String, ticketId: String? = null, error: Throwable? = null) {
            runCatching {
                val facts = JSONObject().put("action", action).put("state", state)
                    .putOpt("errorType", error?.javaClass?.simpleName).put("masterSessionId", runtime.masterId)
                if (ticketId != null) {
                    val assignment = runtime.store.tickets.get(ticketId)?.assignments?.lastOrNull()
                    val worker = com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId(ticketId)
                    facts.put("ticketId", ticketId).put("workerSessionId", worker)
                        .putOpt("assignmentId", assignment?.id).putOpt("assignmentState", assignment?.state)
                        .put("workerRunning", runtime.sessions.running(worker))
                        .putOpt("turnStatus", runtime.inbox.state(worker, "turn-status")?.let(::JSONObject))
                }
                lifecycleTrace.event("workspace.lifecycle", facts)
            }
        }
        private val servicesHost = SuperAgentRuntimeServicesHost(runtime, host,
            workerPrompt = { info ->
                val work = host.executionDirectory(info.directory)
                val paths = listOf(File(binding.root, "AGENTS.md"), File(work, "AGENTS.md")).distinctBy { it.canonicalPath }
                val repository = paths.filter { it.isFile }.map { file ->
                    checkBinding(binding); "Repository instructions (" + file.name + "):\n" + file.readText()
                }
                repository.joinToString("\n\n")
            },
            validateSetup = { candidate, signal -> CompletableFuture.supplyAsync({
                signal.ensureActive(); checkBinding(binding)
                if (candidate.executor.directory.isNotEmpty()) {
                    val root = host.executionDirectory(candidate.executor.directory)
                    require(root.toPath().startsWith(binding.root.toPath()) &&
                        settings().agentDirectories.single { it.projectId == binding.project }.writable) { "执行目录不在可写工作区中" }
                    require(listOf(data, config).none { root.toPath().startsWith(it.canonicalFile.toPath()) }) { "执行目录属于应用私有资料" }
                }
                signal.ensureActive(); checkBinding(binding); Unit
            }, io) },
            applyBlockedCommands = { names, signal ->
                signal.ensureActive(); checkBinding(binding)
                require(names == runtime.store.settings().executor.blockedCommands)
                // Both native Shell and prepare supervisors build read-only PATH
                // shims from this committed setting for every new invocation.
                runtime.store.set("native-command-policy", JSONArray(names))
                CompletableFuture.completedFuture(Unit)
            },
            restartRuntime = { io.execute { restart(binding) } },
            labelOrder = { a, b -> Collator.getInstance().compare(a, b) },
            warning = warning)
        val services = RuntimeServices(runtime, servicesHost)
        val panel = ManagementApi(SuperAgentRuntimeHttpHost(runtime, services, servicesHost))
        val delivery = SuperAgentConversationDelivery(
            ConversationDeliveryScope(binding.workspace.id, binding.workspace.bindingId, binding.libraryId),
            JdbcSqliteDatabase(com.mindtravel.reduction.app.desktopsuperagent.superagent.SessionStore.file(data)),
            object : ConversationDeliveryHost {
                override val lifetime get() = runtime.lifetime
                override fun <T> authorized(scope: ConversationDeliveryScope, access: ConversationDeliveryAccess, action: () -> T): T =
                    peerSettings.withCurrent { phone ->
                        checkScope(scope)
                        fun device(source: String) { require(source == SuperAgentConversationDelivery.DESKTOP || source == phone) { "设备授权已变化" } }
                        when (access) {
                            is ConversationDeliveryAccess.Register -> {
                                device(access.route.targetSource)
                                originals.transaction {
                                    require(libraryId.value == scope.libraryId)
                                    val row = requireNotNull(message(MessageId(access.route.reference.messageId))) { "原消息不存在" }
                                    require(row.role == "user" && row.at == access.route.originAt)
                                    action()
                                }
                            }
                            is ConversationDeliveryAccess.Send -> { device(access.route.targetSource); action() }
                            is ConversationDeliveryAccess.Receive -> {
                                device(access.recipient); access.route?.let { device(it.targetSource) }; action()
                            }
                        }
                    }
                override fun channelAllowed(scope: ConversationDeliveryScope, route: ConversationDeliveryRoute): Boolean =
                    runCatching { checkScope(scope); route.targetSource == SuperAgentConversationDelivery.DESKTOP || route.targetSource == peer.current() }.getOrDefault(false)
                override fun <T : Any> withCurrentOutbound(message: OutboundMessage, action: () -> T): T? = runtime.store.atomic {
                    val current = runtime.store.receipts.get(message.id)
                    if (current?.status == "pending" && current.message.toJson().similar(message.toJson())) action() else null
                }
                override fun fullReport(scope: ConversationDeliveryScope, message: OutboundMessage): JSONObject? {
                    checkScope(scope)
                    return runtime.deliveredReport(message)
                }
                override fun counterpart(scope: ConversationDeliveryScope, recipient: String): String? =
                    if (recipient == SuperAgentConversationDelivery.DESKTOP) peer.current() else SuperAgentConversationDelivery.DESKTOP.takeIf { recipient == peer.current() }
                override fun desktop(scope: ConversationDeliveryScope) = ConversationDeliveryDesktop(conversation(), history())
                override fun wake(scope: ConversationDeliveryScope) = this@DesktopSuperAgent.wake()
                override fun observe(scope: ConversationDeliveryScope, type: String, value: JSONObject) {
                    diagnostics.span("superagent-delivery-" + key(scope.workspaceId, scope.bindingId), "workspace.delivery",
                        JSONObject().put("workspaceId", scope.workspaceId).put("workspaceBinding", scope.bindingId)).event(type, value)
                }
                override fun confirmed(message: OutboundMessage, result: SendResult): CompletionStage<Unit> = runtime.command {
                    require(result != SendResult.waiting)
                    runtime.store.atomic {
                        val previous = runtime.store.receipts.get(message.id)
                        require(previous == null || previous.message.toJson().similar(message.toJson())) { "Source confirmation changed its original outbound message" }
                        runtime.store.receipts.settle(message, if (result == SendResult.sent) "sent" else "channelGone")
                        val saved = requireNotNull(runtime.store.receipts.get(message.id))
                        require(saved.message.toJson().similar(message.toJson()) && saved.status == if (result == SendResult.sent) "sent" else "dropped")
                    }
                    Unit
                }
            })
        val channel = object : SourceChannel {
            override fun supportsFullReport(channel: ChannelRef): Boolean = entry {
                val route = delivery.originalRoute(channel.address)
                route?.targetSource == SuperAgentConversationDelivery.DESKTOP && route.thread == channel.thread
            }
            override fun allowed(address: Map<String, String>, config: NativeData) = entry { delivery.allowed(address, config) }
            override fun send(message: OutboundMessage): CompletionStage<SendResult> {
                if (entry { delivery.wasQueued(message.id) }) return entry { delivery.send(message) }
                val full = runtime.isFullReport(message)
                if (!full && !runtime.isResultReply(message)) return entry { delivery.send(message) }
                return CompletableFuture.supplyAsync({ entry {
                    if (!full) prepareAssistantSummary(message) else {
                        check(delivery.maySummarize(message)) { "Conversation authorization changed" }
                        val report = requireNotNull(runtime.deliveredReport(message))
                        val caption = report.getString("caption")
                        if (report.optBoolean("captionProvided")) caption
                        else report.getString("text").let { body ->
                            prepareAssistantSummary(message,body)?.takeIf { runtime.isReportSummary(body,it) } ?: caption
                        }
                    }
                } },io).thenCompose { summary -> entry { delivery.send(message,summary) } }
            }
            override fun link(address: Map<String, String>, links: Map<String, String>) = entry { delivery.link(address, links) }
        }
        private fun prepareAssistantSummary(message: OutboundMessage, sourceText: String = message.text): String? {
            runtime.lifetime.ensureActive()
            if (!delivery.maySummarize(message)) return null
            val reference = message.channel.address
            val origin = originals.transaction {
                require(libraryId.value==binding.libraryId && reference["libraryId"]==binding.libraryId)
                message(MessageId(reference.getValue("originMessageId")))?.takeIf {
                    it.role=="user" && it.at.toString()==reference["originAt"]
                }?.content
            } ?: return null
            val context = diagnostics.span("superagent-summary-" + key(binding.workspace.id,message.id),"workspace.summary",
                JSONObject().put("workspaceId",binding.workspace.id).put("deliveryId",delivery.deliveryId(message.id))
                    .put("coreMessageId", message.id).putOpt("ticketId", message.ticketId)
                    .putOpt("originMessageId", reference["originMessageId"]))
            runCatching { context.event("workspace.summary.request", JSONObject().put("sourceLength", sourceText.length)) }
            return try {
                val raw = com.mindtravel.reduction.plugin.standard.chat.model.summarizeWorkspaceReply(gateway,settings(),origin,sourceText,context,runtime.lifetime)
                val summary = raw.takeIf { it.isNotBlank() && it != sourceText }?.let(TextLimits::checkedImText)
                runCatching {
                    context.event("workspace.summary.result", JSONObject().put("rawPrefix", raw.take(4096))
                        .put("rawLength", raw.length).put("fallback", summary == null))
                }
                summary
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                runCatching {
                    context.event("workspace.summary.unavailable",JSONObject().put("errorType",error.javaClass.simpleName)
                        .put("fallback", true))
                }
                null
            }
        }
        init {
            runtime.lifetime.onCancel { finishClose() }
        }
        fun finishClose(): CompletableFuture<Unit> = synchronized(entries) {
            closeAttempt?.let { if (!it.isCompletedExceptionally) return@synchronized it }
            retiring = true
            if (calls == 0) drained.complete(Unit)
            val result = CompletableFuture<Unit>()
            closeAttempt = result
            traceLifecycle("close", "requested")
            runtime.stop().thenCompose { drained }.whenComplete { _, failure ->
                if (failure != null) {
                    traceLifecycle("close", "failed", error = failure)
                    result.completeExceptionally(failure)
                }
                else try {
                    delivery.close()
                    contexts.remove(runtime, this)
                    traceLifecycle("close", "completed")
                    result.complete(Unit)
                } catch (error: Throwable) {
                    traceLifecycle("close", "failed", error = error)
                    result.completeExceptionally(error)
                }
            }
            result
        }
        fun <T> entry(action: () -> T): T {
            synchronized(entries) { check(!retiring) { "工作区正在停止" }; calls++ }
            try { return action() }
            finally { synchronized(entries) { calls--; if (retiring && calls == 0) drained.complete(Unit) } }
        }
        private fun checkScope(scope: ConversationDeliveryScope) {
            require(scope.workspaceId == binding.workspace.id && scope.bindingId == binding.workspace.bindingId && scope.libraryId == binding.libraryId)
            checkBinding(binding)
        }
        fun pump() {
            if (!ready || runtime.lifetime.isCancelled || !pumping.compareAndSet(false, true)) return
            CompletableFuture.runAsync({ entry { delivery.deliverDesktop() } }, io).thenCompose {
                fun page(after: Long): CompletionStage<Unit> = entry { delivery.reconcileConfirmations(after) }.thenCompose { result ->
                    result.nextCursor?.let(::page) ?: CompletableFuture.completedFuture(Unit)
                }
                page(0)
            }.whenComplete { _, failure ->
                confirmationHealth.set(if (failure == null) Health("ready", "Device confirmation facts reconciled")
                    else Health("error", "Device confirmation pending: " + failure.javaClass.simpleName))
                pumping.set(false)
            }
        }
    }

    override fun wake() { if (!closed.get()) contexts.values.forEach { it.pump() } }

    /** The binding resolved for one project, without opening a runtime. */
    internal fun bindingFor(project: String): DesktopWorkspaceBinding = binding(project)

    /** Open (or reuse) the one runtime behind a project. Used by the harness boot tests. */
    internal fun runtimeFor(project: String): WorkspaceRuntime = open(binding(project).workspace).join()

    /** Why a chat turn cannot reach the master session, if the role models are incomplete. */
    internal fun conversationProblem(runtime: WorkspaceRuntime): String? =
        contexts[runtime]?.host?.roleModelProblem()

    /** The workspace ids whose runtimes this desktop currently owns. */
    internal fun openWorkspaceIds(): Set<String> = contexts.keys.map { it.config.workspace.id }.toSet()

    private fun open(reference: AssistantWorkspaceRef) = manager.runtime(reference).thenApply { runtime ->
        contexts.getValue(runtime).also { it.ready = true; it.pump() }; runtime
    }
    override fun refresh() {
        if (closed.get()) return
        synchronized(refreshLock) {
            val current = withBindingSnapshot { snapshot, library ->
                if (closed.get()) return@withBindingSnapshot emptyMap()
                val projects = builtinWorkspace.managedProjects(snapshot).toSet()
                val bindings = projects.mapNotNull { project ->
                    runCatching { resolveBinding(project, snapshot, library) }
                        .onFailure { warning("工作区暂不可用：" + project + " (" + it.javaClass.simpleName + ")") }
                        .getOrNull()
                }.associateBy { it.project }
                bindingJournal.retain(projects)
                bindings
            }
            if (closed.get()) return
            for ((project, previous) in active.toMap()) {
                val context = contexts.values.find { it.binding == previous && it.ready }
                if (current[project] != previous || context != null &&
                    context.host.configured() != context.runtime.sessions.exists(context.runtime.masterId)) {
                    active.remove(project, previous)
                    manager.stopIfOwned(previous).whenComplete { _, failure -> if (failure != null) warning("工作区停止未确认：" + project) }
                }
            }
            for ((project, registered) in current) if (active.putIfAbsent(project, registered) == null)
                open(registered.workspace).whenComplete { _, failure -> if (failure != null) { active.remove(project, registered); warning("工作区启动失败：" + project + " (" + failure.javaClass.simpleName + ")") } }
        }
    }
    private fun restart(registered: DesktopWorkspaceBinding) {
        val retiring = runCatching {
            panelRuntimeLock(registered.project).write {
                checkBinding(registered)
                manager.stop(registered)
            }
        }.getOrElse {
            warning("工作区恢复失败：" + registered.project)
            return
        }
        retiring.thenCompose {
            checkBinding(registered)
            open(registered.workspace)
        }.whenComplete { _, failure -> if (failure != null) warning("工作区恢复失败：" + registered.project) }
    }

    private fun panelRuntimeLock(project: String) =
        panelRuntimeLocks.computeIfAbsent(project) { ReentrantReadWriteLock(true) }
    private class WorkspaceChoiceSet(
        val choices: List<AssistantWorkspaceChoice>,
        val bindings: Map<String, DesktopWorkspaceBinding>
    )

    private fun workspaceChoices(access: AssistantWorkspaceAccess): WorkspaceChoiceSet {
        val bound = access.bindings.map { (directory, scope) ->
            binding(directory.projectId).also { require(it.authorizationId == scope) { "工作区授权已变化" } }
        }
        val directories = access.bindings.associate { it.first.projectId to it.first }
        val summaries = workspaceSummaries.read()
        val choices = bound.map { binding ->
            AssistantWorkspaceChoice(binding.project, binding.workspace, workspaceChoiceAbout(
                summaries[binding.project], directories.getValue(binding.project),
                if (summaries[binding.project] == null) topLevelNames(binding.root) else emptyList(),
                cardGrant(binding.project)))
        }
        return WorkspaceChoiceSet(choices, bound.associateBy { it.project })
    }

    private fun maySubmit(project: String): Boolean = WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task") &&
        WorkflowPolicy.workspace(project).let { it.permitsTool("delegate_task") && it.permitsTool(WorkspaceAssistantTools.SEND_REQUEST) }

    /** One request delivery shared by the assistant and by any workspace sending to another. */
    private fun dispatchToWorkspace(
        workspace: AssistantWorkspaceRef,
        reference: AssistantMessageRef,
        target: String,
        turn: String,
        source: String,
        brief: String,
        files: List<RequestAttachment>,
        /** Message attachment ids the sender named; null keeps the legacy whole-message list. */
        submitted: Set<String>? = emptySet(),
        authorize: ((() -> Unit) -> Unit),
        guard: () -> Unit,
        verifySaved: (PersistedAssistantMessage) -> Unit = {}
    ): AssistantIngressReceipt {
        @Suppress("UNCHECKED_CAST")
        fun <T> within(action: () -> T): T {
            var result: Any? = null
            authorize { result = action() }
            return result as T
        }
        within { guard() }
        val runtime = open(workspace).join()
        val context = contexts.getValue(runtime)
        var recorded: List<RequestAttachments.Entry> = emptyList()
        var previousIds: Set<String> = emptySet()
        val trusted = object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(bound: AssistantWorkspaceRef, requested: AssistantMessageRef,
                                                   accept: (PersistedAssistantMessage) -> T): T = within {
                guard()
                context.host.assistantIngress.withAuthorizedMessage(bound, requested) { saved ->
                    verifySaved(saved)
                    if (files.isNotEmpty()) {
                        previousIds = requestAttachments.find(reference.libraryId, reference.messageId, workspace.id)
                            .map { it.id }.toSet()
                        recorded = files.map {
                            requestAttachments.record(reference.libraryId, reference.messageId, source, workspace.id, it.name, it.bytes)
                        }
                    }
                    context.entry { context.delivery.registerOriginal(ConversationDeliveryRoute(requested, saved.atMillis, target, turn)) }
                    accept(saved)
                }
            }
        }
        val receipt = try {
            runtime.submitAssistant(reference, brief, trusted, submitted).join()
        } catch (failure: Throwable) {
            recorded.filter { it.id !in previousIds }.forEach(requestAttachments::discard)
            throw failure
        }
        // A duplicate request is reported as not sent and leaves no new attachment behind.
        if (receipt.received != AssistantReceiveResult.stored)
            recorded.filter { it.id !in previousIds }.forEach(requestAttachments::discard)
        wake()
        tasksChanged()
        return receipt
    }

    /** The send_request tool a workspace session may call to hand its ticket's original to another workspace. */
    private fun workspaceSendRequest(source: DesktopWorkspaceBinding, reference: AssistantMessageRef,
                                     readFile: (String) -> ByteArray): ChatTool? {
        val pool = runCatching { workspaceChoices(assistantAccess()) }.getOrNull() ?: return null
        val choices = pool.choices.filter { it.project != source.project && maySubmit(it.project) }
        if (choices.isEmpty()) return null
        val host = object : AssistantToolsHost {
            override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                                attachments: List<RequestAttachment>): AssistantSubmission {
                WorkspaceRequestGuard.requireOtherWorkspace(source.project, workspace.id)
                return AssistantSubmission(submitFromWorkspace(source, reference, workspace, brief, attachments), false)
            }
            override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject =
                error("工作区的 send_request 不读取结果")
        }
        return SendRequestTool(reference, choices, host, failOnDuplicate = true, readFile = readFile)
    }

    private fun submitFromWorkspace(source: DesktopWorkspaceBinding, reference: AssistantMessageRef,
                                    targetWorkspace: AssistantWorkspaceRef, brief: String,
                                    attachments: List<RequestAttachment>): AssistantIngressReceipt {
        WorkspaceRequestGuard.requireOtherWorkspace(source.project, targetWorkspace.id)
        val targetBinding = binding(targetWorkspace.id)
        fun guard() {
            checkBinding(source)
            checkBinding(targetBinding)
            require(maySubmit(targetWorkspace.id)) { "当前工作区不允许接收新需求" }
        }
        return dispatchToWorkspace(targetWorkspace, reference, SuperAgentConversationDelivery.DESKTOP,
            AssistantIngress.triggerId(reference), source.project, brief, attachments,
            authorize = { action -> peerSettings.withCurrent { guard(); action() } }, guard = ::guard)
    }

    fun assistant(origin: DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                  target: String = SuperAgentConversationDelivery.DESKTOP, notify: Boolean = true,
                  authority: WorkspaceAuthorization? = null): AssistantToolsBinding {
        if (origin == null) return AssistantToolsBinding(emptyList(), { it })
        val reference = AssistantMessageRef(requireNotNull(origin.libraryId), requireNotNull(origin.conversationId), origin.messageId)
        val set = workspaceChoices(access)
        val choices = set.choices
        fun check(workspace: AssistantWorkspaceRef) {
            require(choices.any { it.workspace == workspace })
            checkBinding(set.bindings.getValue(workspace.id))
            require(assistantAccess() == access) { "工作区授权已变化" }
            require(originals.libraryId.value == reference.libraryId)
        }
        fun <T> authorized(workspace: AssistantWorkspaceRef, action: () -> T): T {
            fun perform(): T = peerSettings.withCurrent { current ->
                require(target == SuperAgentConversationDelivery.DESKTOP || target == current) { "原消息设备授权已变化" }
                check(workspace); action()
            }
            return if (authority == null) perform() else authority.withCurrent(::perform)
        }
        fun deliverableReason(failure: Throwable): String {
            var cause = failure
            while ((cause is java.util.concurrent.CompletionException ||
                    cause is java.util.concurrent.ExecutionException) && cause.cause != null) cause = cause.cause!!
            return cause.message?.takeIf { it.isNotBlank() } ?: "交付的文件读不出来"
        }
        // A file the assistant names by the id it already receives (a user file on this turn, or a
        // card attachment), or a file another workspace delivered, named by that result's reference.
        // The host reads the bytes here, under this turn's grant.
        fun readReference(ref: String): RequestReference {
            val delivered = runCatching { WorkspaceResultRef.fromJson(JSONObject(ref)) }.getOrNull()
            if (delivered != null) {
                require(delivered.harnessId == WorkspaceAssistantTools.HARNESS_ID) { "结果引用不属于这个助手" }
                val choice = choices.singleOrNull { it.workspace == delivered.workspace }
                    ?: throw IllegalArgumentException("助手现在读不到交付这个文件的工作区：它已不是本轮可读的工作区")
                authorized(choice.workspace) {}
                val bytes = try { manager.readDeliverable(delivered).join() } catch (failure: Throwable) {
                    throw IllegalArgumentException(deliverableReason(failure))
                }
                authorized(choice.workspace) {}
                return RequestReference(bytes, null)
            }
            fun perform(): RequestReference = synchronized(settingsLock) {
                require(target == SuperAgentConversationDelivery.DESKTOP || peer.current() == target) { "原消息设备授权已变化" }
                PersonalReference.resolve(originals, reference.libraryId, ref, origin.attachments)
            }
            return if (authority == null) perform() else authority.withCurrent(::perform)
        }
        val default = builtinWorkspace.id.takeIf { name -> choices.any { it.project == name } && maySubmit(name) }
        val cardScope = personalCards.cardWriteScope()
        val cardReads = CardReadTools({ personalCards }, checkAccess = {
            require(originals.libraryId.value == reference.libraryId) { "原库已切换，已停止读取卡片" }
            require(personalCards.cardWriteScope() == cardScope) { "卡库已切换，请重新查询卡片" }
        }, mayRead = { name -> personalCards.findCards(name).isNotEmpty() }).tools()
        return WorkspaceAssistantTools(reference, choices, object : AssistantToolsHost {
            override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                                attachments: List<RequestAttachment>): AssistantSubmission {
                // Files named on this user message keep their chat identity; other references travel
                // as request attachments. The user's unnamed files go nowhere.
                val named = attachments.mapNotNull { it.original }.toSet()
                val files = attachments.filter { it.original == null }
                val receipt = dispatchToWorkspace(workspace, reference, target, turn, AssistantIngress.SOURCE, brief, files,
                    submitted = named,
                    authorize = { action -> authorized(workspace) { action() } },
                    guard = { require(maySubmit(workspace.id)) { "当前工作区不允许接收新需求" } },
                    verifySaved = { saved ->
                        require(saved.atMillis == origin.at) { "原消息时间已变化" }
                        val byId = saved.originals.associate { it.id to com.mindtravel.reduction.runtime.api.workflow.OriginAttachment(
                            it.id, it.name, it.mediaType, it.sha256) }
                        require(named.all { id -> byId[id] == origin.attachments.singleOrNull { it.id == id } }) {
                            "原消息附件清单已变化"
                        }
                    })
                return AssistantSubmission(receipt, notify && receipt.received != AssistantReceiveResult.filtered)
            }
            override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject {
                authorized(workspace) {}
                val result = resultRouting.read(workspace, query, reference).join()
                return authorized(workspace) { result }
            }
            override fun ask(workspace: AssistantWorkspaceRef, question: String): String? {
                authorized(workspace) {}
                val runtime = open(workspace).join()
                val id = java.util.UUID.randomUUID().toString().take(8)
                // Read by the workspace before its next step: the question waits for the tool call in hand.
                val answer = questions.ask(id, question) { wording ->
                    runtime.sessions.prompt(runtime.masterId, "assistant-question:$id", wording, DeliveryMode.Steer).join()
                }
                return authorized(workspace) { answer }
            }
        }, cardTools = cardReads, defaultSubmitProject = default, requireSubmitProject = default == null || authority != null,
            readReference = ::readReference).binding.let { bound ->
            val projects = choices.map { it.project }.filter(::maySubmit)
            bound.copy(tools = bound.tools.mapNotNull { tool ->
                // The fixed assistant protocol tools come from the harness without their own metadata.
                val declared = if (tool.metadata == CapabilityMetadata()) object : ChatTool by tool {
                    override val metadata = CapabilityMetadata(provider = CapabilityProvider.WORKSPACE,
                        resources = setOf(CapabilityResource.PATHS))
                } else tool
                if (declared.spec.name != WorkspaceAssistantTools.SEND_REQUEST) declared
                else if (projects.isEmpty()) null
                else object : ChatTool by declared {
                    override val spec = declared.spec.copy(parameters = declared.spec.parameters.map {
                        if (it.name == "project") it.copy(choices = projects) else it
                    })
                }
            })
        }
    }
    override fun pending(source: String): JSONArray = JSONArray().apply {
        contexts.values.filter { it.ready && !it.runtime.lifetime.isCancelled }.forEach { context ->
            val rows = context.entry { context.delivery.pending(source) }
            for (index in 0 until rows.length()) put(rows.getJSONObject(index))
        }
    }

    private fun attentionChannel(context: Context, ticket: Ticket): ChannelRef? {
        val attention = ticket.attention ?: return null
        val triggers = context.runtime.store.triggers
        // Match the Core's reply routing order for the current question.
        val channel = attention.triggerId?.let(triggers::get)?.channel
            ?: triggers.get(ticket.origin.triggerId)?.channel ?: ticket.channels.firstOrNull() ?: return null
        return channel.takeIf { it.source == AssistantIngress.SOURCE }
    }

    private fun attentionRoute(context: Context, ticket: Ticket): ConversationDeliveryRoute? {
        val channel = attentionChannel(context, ticket) ?: return null
        val route = context.delivery.originalRoute(channel.address) ?: return null
        if (route.thread != channel.thread) return null
        val thread = ThreadRef(AssistantIngress.SOURCE, channel.thread)
        val subscribed = context.runtime.store.threads.get(threadKey(thread))
        if (subscribed == null || ticket.id !in subscribed.subscriptions || ticket.id in subscribed.context.orEmpty()) return null
        return route
    }

    private fun attentionAnswerId(runtime: WorkspaceRuntime, ticket: String, version: String) =
        "attention-answer-" + key("attention-input", runtime.config.workspace.bindingId, ticket, version)

    override fun attentionQuestions(): List<JSONObject> =
        builtinWorkspace.managedProjects(savedSettings()).map { project -> binding(project) }
        .filter(manager::hasOpenAttention).flatMap { bound ->
            val runtime = open(bound.workspace).join()
            runtime.command {
                val context = contexts.getValue(runtime)
                runtime.store.tickets.open().mapNotNull { ticket ->
                    val question = ticket.attention ?: return@mapNotNull null
                    val version = "attention-" + question.id
                    val id = attentionAnswerId(runtime, ticket.id, version)
                    if (runtime.store.get("archived:$id") == true || attentionRoute(context, ticket) == null) return@mapNotNull null
                    val ref = AssistantMessageRef(bound.libraryId, DesktopSuperAgentWorkspaceHost.CONVERSATION, id)
                    if (runtime.store.triggers.get(AssistantIngress.triggerId(ref)) != null) return@mapNotNull null
                    JSONObject().put("project", bound.project).put("order", ticket.id).put("version", version)
                        .put("kind", "input").put("subject", "orchestrator").put("title", ticket.title).put("text", question.question)
                }
            }.join().also { checkBinding(bound) }
        }

    override fun answerAttention(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject {
        val bound = binding(args.getString("project"))
        val ticketId = args.getString("order")
        val version = args.getString("version")
        val note = args.optString("note").trim()
        val decision = args.getString("decision")
        require(decision == "archive" && note.isEmpty() || decision == "input" && note.length in 1..2000)
        val runtime = open(bound.workspace).join()
        val context = contexts.getValue(runtime)
        runtime.receiveFromSource { receive ->
            fun perform() = peerSettings.withCurrent { phone ->
                require(origin.isEmpty() || origin == phone) { "手机授权已变化" }
                checkBinding(bound)
                val id = attentionAnswerId(runtime, ticketId, version)
                val ref = AssistantMessageRef(bound.libraryId, DesktopSuperAgentWorkspaceHost.CONVERSATION, id)
                val previous = runtime.store.triggers.get(AssistantIngress.triggerId(ref))
                val archived = runtime.store.get("archived:$id") == true
                if (previous != null || archived) {
                    require(if (archived) decision == "archive" else decision == "input" && previous?.text == note) {
                        "这版问题已处理"
                    }
                    if (previous != null) require(ticketId in runtime.store.triggers.disposition(previous.id)?.fanout.orEmpty()) {
                        "当前 Source 没有把回答送入该任务"
                    }
                } else {
                    val ticket = requireNotNull(runtime.store.tickets.get(ticketId)) { "任务已变化" }
                    val attention = requireNotNull(ticket.attention?.takeIf { liveTicket(ticket) }) { "问题已变化" }
                    require(version == "attention-" + attention.id &&
                        (!args.has("questionText") || args.getString("questionText") == attention.question)) { "问题已变化" }
                    val channel = requireNotNull(attentionChannel(context, ticket)) { "原 Source 或对话授权已变化" }
                    val route = requireNotNull(attentionRoute(context, ticket)) { "原 Source 或对话授权已变化" }
                    if (decision == "archive") {
                        runtime.store.set("archived:$id", true)
                    } else {
                        val saved = originals.transaction {
                            require(libraryId.value == bound.libraryId)
                            require(message(MessageId(route.reference.messageId))?.let { it.role == "user" && it.at == route.originAt } == true) {
                                "原对话已清空或消息已变化"
                            }
                            val answer = message(MessageId(id)) ?: PersonalMessage(MessageId(id), "user", note, System.currentTimeMillis()).also { put(it) }
                            require(answer.role == "user" && answer.content == note) { "重试的回答与已保存原文不一致" }
                            answer
                        }
                        context.delivery.registerOriginal(ConversationDeliveryRoute(ref, saved.at, route.targetSource, route.turn, channel.thread))
                        val receipt = AssistantIngress(bound.workspace, context.host.assistantIngress, receive)
                            .submit(ref, note, ThreadRef(AssistantIngress.SOURCE, channel.thread))
                        check(ticketId in runtime.store.triggers.disposition(receipt.triggerId)?.fanout.orEmpty()) {
                            "当前 Source 没有把回答送入该任务"
                        }
                    }
                }
                JSONObject().put("ok", true)
            }
            if (authority == null) perform() else authority.withCurrent(::perform)
        }.join()
        if (decision == "input") conversation().reloadPersonalMessages()
        wake()
        tasksChanged()
        return JSONObject().put("ok", true)
    }
    override fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean =
        contexts.values.filter { it.ready && !it.runtime.lifetime.isCancelled }.any { context ->
            context.entry { context.delivery.acknowledge(source, id, receipt) }
        }.also { if (it) { wake(); tasksChanged() } }
    override fun read(project: String, query: String?, offset: Long): JSONObject {
        require(offset >= 0)
        // A folder row under a hidden global runtime has no tasks of its own. The task list and
        // its counts live on the one 全部任务 row, so a read aimed at a folder is empty, not a
        // reason to open a second runtime.
        if (folderOnly(project)) return JSONObject().put("protocol", "superagent-workspace-v1")
            .put("workspaceIdentity", "").put("workspaceBinding", "")
            .put("tickets", JSONArray()).put("tickets_total", 0)
            .put("offset", offset).put("has_more", false)
        val registered = binding(project)
        val reference = registered.workspace
        val value = manager.read(reference, query).join().put("protocol", "superagent-workspace-v1")
        if (query == null) {
            val runtime = open(reference).join()
            runtime.command {
                val tickets = runtime.store.tickets.list()
                val first = offset.coerceAtMost(tickets.size.toLong()).toInt()
                val selected = tickets.drop(first).take(30)
                value.put("tickets", JSONArray(selected.map { ticket ->
                    val id = com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId(ticket.id)
                    ticketCard(ticket).put("resultReference",reference.superAgentResultRef("ticket/${ticket.id}/result").toJson())
                        .put("origin_trigger_id", ticket.origin.triggerId)
                        .also { card -> HostFailures.read(runtime, ticket)?.let { failure ->
                            card.put("failure", JSONObject().put("code", failure.optString("code"))
                                .put("user_message", failure.optString("user_message"))
                                .put("detail_read", "ticket/${ticket.id}/failure-detail"))
                        } }
                        // What the worker was handed, in the runtime's own input projection: a reader
                        // can check the ticket's inputs rather than trusting the user's sentence.
                        .put("inputs", JSONArray(ticket.inputs.map { inputLine(ticket, it, worker = true) }))
                        .put("worker", JSONObject().put("running", runtime.sessions.running(id))
                        .put("exists", runtime.sessions.exists(id))
                        .put("turnStatus", runtime.inbox.state(id, "turn-status")?.let(::JSONObject) ?: JSONObject.NULL)
                        .put("lastError", runtime.inbox.state(id, "last-error")?.let(::JSONObject) ?: JSONObject.NULL))
                })).put("tickets_total", tickets.size)
                    .put("offset", offset).put("has_more", first + selected.size < tickets.size)
            }.join()
        }
        checkBinding(registered)
        return value.put("workspaceIdentity",reference.bindingId).put("workspaceBinding",registered.authorizationId)
    }
    /**
     * Counts come from the ticket store behind the workspace, not from a UI cache. They are read
     * before any engine starts, so the read-only database scan in [DesktopWorkspaces] stays the
     * source; it now sits behind this harness-neutral interface.
     */
    private fun registeredTaskCounts(registered: DesktopWorkspaceBinding): JSONObject =
        manager.taskCounts(registered).also { checkBinding(registered) }
    override fun taskCounts(project: String): JSONObject =
        if (folderOnly(project)) JSONObject() else registeredTaskCounts(binding(project))
    override fun taskDetails(project: String, query: String?, offset: Long): JSONObject = read(project, query, offset)

    /**
     * The person's folders, separate from the runtimes this harness keeps open. A hidden global
     * runtime contributes one 全部任务 row with the four counts and no folder of its own; the
     * person's folders carry their permission only. The old harness keeps one row with counts per
     * folder exactly as before.
     */
    override fun workspaces(): JSONObject {
        val current = savedSettings()
        val managed = builtinWorkspace.managedProjects(current).toSet()
        val listed = builtinWorkspace.listedProjects(current)
        val directories = builtinWorkspace.effectiveSettings(current).agentDirectories
            .filter { it.projectId.isNotBlank() }.associateBy { it.projectId }
        fun row(project: String, name: String, directory: AgentDirectory?, allTasks: Boolean,
                folderOnly: Boolean): JSONObject {
            val registered = if (folderOnly) null else runCatching { binding(project) }.getOrNull()
            val counts = registered?.let { runCatching { registeredTaskCounts(it) }.getOrNull() }
            val available = directory?.let {
                runCatching { platform.localPath(it.path).isDirectory }.getOrDefault(false)
            } ?: false
            return JSONObject().put("project", project).put("name", name)
                .put("scope", registered?.authorizationId.orEmpty())
                .put("writable", directory?.writable ?: false)
                .put("available", available || registered != null)
                .put("taskCounts", counts ?: JSONObject.NULL)
                .apply { if (allTasks) put("allTasks", true) }
                .apply { if (folderOnly) put("folderOnly", true) }
        }
        val rows = ArrayList<JSONObject>()
        for (project in listed) {
            val directory = directories[project] ?: continue
            rows += row(project, project, directory, allTasks = false, folderOnly = project !in managed)
        }
        for (project in managed.filter { it !in listed }) {
            rows += row(project, if (project == builtinWorkspace.id) "全部任务" else project,
                directories[project], allTasks = true, folderOnly = false)
        }
        return JSONObject().put("protocol", "superagent-workspace-v1").put("workspaces", JSONArray(rows))
    }
    override fun panel(request: WorkspacePanelRequest, phone: WorkspaceAuthorization?): JSONObject {
        val registered = binding(request.project)
        fun authorize() {
            checkBinding(registered)
            require(request.workspaceId == registered.workspace.id && request.authorizationId == registered.authorizationId) {
                "工作区绑定或授权已变化"
            }
        }
        val authority = object : SettingsAuthority {
            override fun <T> withCurrent(action: () -> T): T {
                fun run() = peerSettings.withCurrent { authorize(); action() }
                return if (phone == null) run() else phone.withCurrent(::run)
            }
        }
        authority.withCurrent { Unit }
        // A settings save can schedule a restart from the Runtime control thread.
        // Keep the selected Runtime available through the response, without holding the authority gate.
        return panelRuntimeLock(registered.project).read {
            authority.withCurrent { Unit }
            val runtime = open(registered.workspace).join()
            val invocation = SettingsInvocation(runtime.lifetime, authority, ::authorize)
            val route = request.request
            val apiRequest = com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ApiRequest(route.method, route.path, route.query, route.body)
            val response = contexts.getValue(runtime).panel.handle(apiRequest, invocation).toCompletableFuture().join()
            authority.withCurrent {
                JSONObject().put("workspaceId", registered.workspace.id).put("workspaceBinding", registered.authorizationId)
                    .put("status", response.status).put("body", response.jsonText())
            }
        }
    }
    override fun change(project: String, id: String, action: String, expectedScope: String?,
               authority: WorkspaceAuthorization?): JSONObject {
        // Folder rows show permissions only; task actions stay on the one 全部任务 row.
        require(!folderOnly(project)) { "文件夹不单独承载任务" }
        val registered = binding(project)
        val reference = registered.workspace
        require(expectedScope == null || expectedScope == registered.authorizationId) { "工作区绑定已变化" }
        val runtime = open(reference).join()
        val context = contexts.getValue(runtime)
        val result = runtime.peopleCommand { engine ->
            fun perform(): JSONObject = peerSettings.withCurrent {
                checkBinding(registered)
                context.traceLifecycle(action, "requested", id)
                try {
                    when (action) {
                        "cancel" -> engine.stopTicket(id)
                        "retry", "resume" -> engine.retryTicket(id)
                        else -> error("未知工作区操作")
                    }
                    context.traceLifecycle(action, "applied", id)
                } catch (failure: Exception) {
                    context.traceLifecycle(action, "failed", id, failure)
                    throw failure
                }
                JSONObject().put("ok", true).put("ticket", id)
            }
            if (authority == null) perform() else authority.withCurrent(::perform)
        }.join()
        tasksChanged()
        return result
    }
    override fun openFolder(project: String) {
        // A folder row opens the person's saved directory directly; it does not need a runtime.
        if (folderOnly(project)) {
            val directory = requireNotNull(settings().agentDirectories.singleOrNull { it.projectId == project }) {
                "工作区未绑定"
            }
            val root = platform.localPath(directory.path).canonicalFile
            require(root.isDirectory) { "工作区目录不可用" }
            platform.openFolder(root)
            return
        }
        platform.openFolder(binding(project).root)
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) timer.shutdown()
        manager.shutdown().join()
        CompletableFuture.allOf(*contexts.values.map { it.finishClose() }.toTypedArray()).join()
        synchronized(bindingLock) { bindingJournal.close() }
        standing?.close()
        io.shutdown()
        check(io.awaitTermination(10, TimeUnit.SECONDS) && timer.awaitTermination(10, TimeUnit.SECONDS)) { "Desktop workspace I/O did not stop" }
    }
}
