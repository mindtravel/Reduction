package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopStartupTiming
import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceCommandRunner

import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceRepository
import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceToolFactory
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.platform.executionFile
import com.mindtravel.reduction.app.desktopsuperagent.superagent.parseExecutor
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceCommandRequest
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ReportDeliverables
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.TicketGrantStore
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import com.mindtravel.reduction.runtime.permissions.workspaceDirectories

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles



import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.tool.workspace.LocalAgent
import com.mindtravel.reduction.runtime.model.LocalAgentEnvironment
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.app.desktopsuperagent.superagent.desktopCommandAccess
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaces
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentRuntimeHttpHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentRuntimeServicesHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopSuperAgentWorkspaceHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.CardRepositorySummaryCards
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostAuthority
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostDiagnostics
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostExecution
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostSessions
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostStorage
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostTools

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.app.desktopcommon.host.TaskHarness
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsAuthority
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ManagementApi
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketOfSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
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
 * composed prompt followed by the beta card-delivery rule and, when the task carries the
 * computer-use tool group, its three behavior rules.
 */
internal fun composedSessionPrompt(
    role: SessionRole,
    taskGroups: Set<String> = emptySet(),
    computerUseGroups: Set<String> = emptySet(),
    composed: () -> String
): String = if (role == SessionRole.orchestrator) betaMasterPrompt()
else buildString {
    append(composed())
    append("\n\n")
    append(com.mindtravel.reduction.runtime.api.prompt.ModelText.text("harness/superagent-beta/worker/delivery"))
    if (taskGroups.any { it in computerUseGroups }) {
        append("\n")
        append(com.mindtravel.reduction.runtime.api.prompt.ModelText.text("harness/superagent-beta/worker/computer-use"))
    }
}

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
    private val authority: DesktopHostAuthority,
    private val conversations: DesktopHostConversations,
    private val storage: DesktopHostStorage,
    private val diagnostics: DesktopHostDiagnostics,
    private val execution: DesktopHostExecution,
    private val tools: DesktopHostTools = DesktopHostTools(),
    private val conversationHost: BetaConversationHost? = null,
) : TaskHarness {
    private val data = storage.data
    private val config = storage.config
    private val beta = DesktopBetaWorkspace(data)
    private val io = Executors.newCachedThreadPool { task -> java.lang.Thread(task, "superagent-desktop-io").apply { isDaemon = true } }
    private val peerSettings = PeerSettingsGate(authority.peer, authority.settingsLock)
    private val timer = Executors.newSingleThreadScheduledExecutor { task -> java.lang.Thread(task, "superagent-delivery").apply { isDaemon = true } }
    private val contexts = ConcurrentHashMap<WorkspaceRuntime, Context>()
    private val active = ConcurrentHashMap<String, DesktopWorkspaceBinding>()
    private val panelRuntimeLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val closed = AtomicBoolean()
    private val refreshLock = Any()
    private val bindingLock = Any()
    private val bindingJournal = DesktopWorkspaceRegistry(File(data, "native-runtime/workspace-bindings.sqlite3"))
    /** Every coding-assistant session on this computer, read from the programs that run them. */
    private val agentSessions = com.mindtravel.reduction.runtime.model.AgentSessionDirectory.of(
        com.mindtravel.reduction.app.desktopcommon.host.installedSubscriptionModelPlugins.map { it.bind(beta.id) })
    private val manager = DesktopWorkspaces(File(data, "native-runtime"), ::createHost,
        { SuperAgentSettings(sources = mapOf("assistant" to SourceInstance(true, emptyMap())),
            policy = PolicyConfig(sources = mapOf("assistant" to SourcePolicy(allowed = listOf(AllowedSender("person")))))) }, io,
        { beta.stateDirectory }, { beta.workRoot },
        { binding, stateDirectory, taskRoot, store ->
            TaskWorkMigration(stateDirectory, data, taskRoot,
                File(data, "native-runtime/task-work-migration.json"), binding.workspace.bindingId,
                { message -> diagnostics.warning(message) }).run(store)
        }, agentSessionOf = agentSessions::sessionOf)
    /** One host-owned authorization sidecar per ticket; no second copy lives in the engine Ticket. */
    private val ticketGrants = TicketGrantStore(File(data, "native-runtime/ticket-grants.json"))
    /** The ticket's workspaces live beside its grant in the same host-owned sidecar pattern. */
    private val ticketWorkspaces = TicketListStore(File(data, "native-runtime/ticket-workspaces.json"), "ticket-workspaces.json")
    /** Accept fields staged by the route call before the engine creates the ticket and starts its worker. */
    private val pendingWorkspaces = ConcurrentHashMap<String, List<String>>()
    private val pendingDeliverables = ConcurrentHashMap<String, List<String>>()
    private val pendingExecutors = ConcurrentHashMap<String, String>()
    /** Tickets created after this build started get a fresh allow-list; older ones keep the old gate. */
    private val grantsInstalledAt = java.time.Instant.now()
    private val workspaceAccessLock = Any()
    private val taskWorkRoot = File(beta.workRoot, "work")
    /** The authorization snapshot the native launcher already reconciled; null means it has not run. */
    private var reconciledWorkspaceAccess: List<WorkspaceAccess>? = null

    private fun settings() = beta.effectiveSettings(authority.savedSettings())
    internal fun assistantAccess(snapshot: AppSettings = authority.savedSettings()) =
        AssistantWorkspaceAccess.resolve(beta.effectiveSettings(snapshot), ::scope)
    internal fun cardGrant(project: String, snapshot: AppSettings = authority.savedSettings()) =
        WorkflowPolicy.cardGrant(project, beta.defaultGrant(project, snapshot))

    /** The person's workspaces by name and writable flag; the harness's own root is not one. */
    internal fun authorizedWorkspaces(snapshot: AppSettings = settings()): List<Pair<String, Boolean>> =
        snapshot.agentDirectories.filter { it.projectId.isNotBlank() && it.projectId != beta.id }
            .map { it.projectId to it.writable }

    /** The master's per-turn fact: which workspaces it may name, without any path. */
    internal fun masterWorkspaces(): List<JSONObject> = authorizedWorkspaces().map { (name, writable) ->
        JSONObject().put("name", name).put("writable", writable)
    }

    /** What the host recorded for a ticket; null means no row was written. */
    internal fun ticketWorkspaceNames(ticketId: String): List<String>? = ticketWorkspaces.read(ticketId)

    // Settings changes and delivery events wake work directly. Keep a slower recovery pass for missed events.
    init { timer.scheduleWithFixedDelay({ runCatching {
        DesktopStartupTiming.measure("periodicRefresh") { refresh() }
        DesktopStartupTiming.measure("periodicWake") { wake() }
    }.onFailure { diagnostics.warning("工作区刷新失败：" + it.javaClass.simpleName) } }, 30, 30, TimeUnit.SECONDS) }
    // Delivery and tool authorization can enter from a personal-library transaction.
    // Always acquire that transaction before the registration lock.
    private fun <T> withBindingSnapshot(action: (AppSettings, String) -> T): T = storage.originals.transaction {
        synchronized(bindingLock) { action(authority.savedSettings(), libraryId.value) }
    }

    private fun binding(project: String): DesktopWorkspaceBinding =
        withBindingSnapshot { settings, library -> resolveBinding(project, settings, library) }

    private fun resolveBinding(project: String, current: AppSettings, library: String): DesktopWorkspaceBinding =
        WorkspaceStageProbe.measure("resolveBinding") {
            beta.prepare(project, current)
            val effective = beta.effectiveSettings(current)
            val directory = requireNotNull(effective.agentDirectories.singleOrNull { it.projectId == project }) { "工作区未绑定" }
            val root = execution.platform.localPath(directory.path).canonicalFile
            require(root.isDirectory) { "工作区目录不可用" }
            val grant = cardGrant(project, current)
            val fileKey = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java).fileKey()?.toString().orEmpty()
            val legacyFingerprint = key("superagent-workspace-v1", library, project, root.path, fileKey,
                directory.access.wire + ":" + directory.protectGit,
                grant.personal.toString(), grant.personal.toString(), grant.card.sorted().joinToString(","),
                grant.cardNames?.let { JSONArray(it.sorted()).toString() } ?: "all", grant.denyTools.sorted().joinToString(","))
            val access=requireNotNull(WorkspaceAccess.read(project,effective,execution.platform::localPath))
            val fingerprint=key(legacyFingerprint,JSONArray(access.excluded).toString())
            val registered=bindingJournal.resolve(library,project,root,fingerprint,legacyFingerprint)
            DesktopWorkspaceBinding(project,registered.workspace,root,library,registered.authorizationId,registered.stateDirectoryName)
        }
    /**
     * A folder the person sees but that has no runtime of its own belongs to no per-folder task
     * store: only the harness's hidden global runtime carries tasks. Such a folder has no scope.
     */
    private fun folderOnly(project: String): Boolean {
        if (project == beta.id) return false
        val settings = authority.savedSettings()
        return project in beta.listedProjects(settings) && project !in beta.managedProjects(settings)
    }

    override fun scope(project: String): String =
        if (folderOnly(project)) "" else runCatching { binding(project).authorizationId }.getOrDefault("")
    /** Only a consumed, host-issued report can supply a link or undo entry. Never resolve by title. */
    private fun reportReply(runtime: WorkspaceRuntime, binding: DesktopWorkspaceBinding, messageId: String): CardLinks.Reply {
        val source = runtime.store.get(ReportDeliverables.relayKey(messageId)) as? JSONObject ?: return CardLinks.Reply()
        val ticket = runtime.store.tickets.get(source.getString("ticket")) ?: return CardLinks.Reply()
        val items = runtime.store.get(source.getString("report")) as? JSONArray ?: return CardLinks.Reply()
        checkBinding(binding)
        val names = storage.personalCards.list().associate { it.id to it.name }
        val visible = visibleCards(binding, ticket, items, names)
        val current = cardGrant(binding.project)
        val granted = ticketGrant(binding, ticket)
        fun readable(id: String): String? {
            val name = names[id] ?: return null
            return name.takeIf { current.permits("read", it) && granted.permitsCard("read", it) }
        }
        val cards = visible.entries.map { (id, name) -> CardLinks.link(id, name) }
        val edits = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val session = workerSessionId(ticket.id)
        val reportAt = source.getString("report").removePrefix(ReportDeliverables.storeKey(ticket.id, ""))
        val assignment = ticket.assignments.lastOrNull { it.report?.at == reportAt } ?: ticket.assignments.lastOrNull()
        val since = assignment?.startedAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
        for (key in runtime.store.keys("native-tool-receipt:")) {
            val record = runtime.store.get(key) as? JSONObject ?: continue
            if (record.optLong("at", 0L) < since) continue
            val identity = record.optJSONObject("identity") ?: continue
            if (identity.optString("sessionId") != session) continue
            val proofs = record.optJSONArray("proofs") ?: continue
            for (index in 0 until proofs.length()) {
                val proof = proofs.optJSONObject(index) ?: continue
                if (proof.optString("kind") != "card_edit") continue
                val id = proof.optString("ref")
                val before = proof.optString("previousRevision")
                val after = proof.optString("revision")
                if (id.isBlank() || before.isBlank() || after.isBlank()) continue
                edits.getOrPut(id) { ArrayList() } += before to after
            }
        }
        val undos = edits.mapNotNull { (id, changes) ->
            val starts = changes.map { it.first }.toSet() - changes.map { it.second }.toSet()
            if (starts.size != 1) return@mapNotNull null
            readable(id)?.let { CardLinks.undo(id, it, starts.single()) }
        }
        return CardLinks.Reply(cards, CardLinks.distinctUndos(undos))
    }

    private fun visibleCards(binding: DesktopWorkspaceBinding, ticket: Ticket, items: JSONArray,
                             names: Map<String,String>): Map<String,String> {
        val current = cardGrant(binding.project)
        val granted = ticketGrant(binding, ticket)
        return buildMap {
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                if (item.optString("kind") != ReportDeliverables.CARD) continue
                val id = item.optString("cardId").takeIf { it.isNotBlank() } ?: continue
                val name = names[id] ?: continue
                if (current.permits("read", name) && granted.permitsCard("read", name)) put(id, name)
            }
        }
    }

    private fun checkBinding(expected: DesktopWorkspaceBinding) {
        check(!closed.get() && binding(expected.project) == expected) { "工作区、卡库或授权已变化" }
    }
    private fun createHost(reference: AssistantWorkspaceRef): DesktopSuperAgentWorkspaceHost {
        val binding = binding(reference.id)
        require(binding.workspace == reference) { "工作区绑定已变化" }
        // Every workspace reads and writes through the one personal library; grants limit what it may do.
        val cards = storage.personalCards
        val protectedRoots = beta.protectedRoots(data, config)
        val roots: (() -> List<Pair<Path, Boolean>>) = {
            WorkspaceAccess.readAll(settings(), execution.platform::localPath).map { Path.of(it.root) to it.writable }
        }
        // The main session has no ticket and only reads: it may open every authorized folder, never
        // write one. The worker tools get the ticket layout inside workspaceToolFactory.
        val readRoots: (() -> List<Pair<Path, Boolean>>) = {
            WorkspaceAccess.readAll(settings(), execution.platform::localPath).map { Path.of(it.root) to false }
        }
        val repository = DesktopWorkspaceRepository(execution.platform, binding.project, binding.root, ::settings,
            { cardGrant(binding.project) }, cards, storage.cardSources, protectedRoots, roots = readRoots)
        val factory = workspaceToolFactory(execution.platform, ::settings, cards,
            CardFiles(execution.platform, cards, File(data, "exports"), storage.privacy),
            storage.cardSources, execution.researchSettings, roots = roots,
            memoTool = tools.memoTool,
            registerBusiness = tools.registerNativeTools)
        val contextsForLogs = ConcurrentHashMap<String, DiagnosticSpan>()
        fun diagnostic(info: SessionInfo?) = contextsForLogs.computeIfAbsent(info?.id ?: "workspace") {
            diagnostics.log.span("superagent-" + key(binding.libraryId, reference.id, reference.bindingId, it),
                "workspace", JSONObject().put("workspaceId", reference.id).put("workspaceBinding", reference.bindingId).putOpt("sessionId", info?.id))
        }
        val ingress = object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                                   accept: (PersistedAssistantMessage) -> T): T {
                checkBinding(binding); require(workspace == binding.workspace)
                return storage.originals.transaction {
                    require(libraryId.value == reference.libraryId && reference.conversationId == DesktopSuperAgentWorkspaceHost.CONVERSATION)
                    val saved = requireNotNull(message(MessageId(reference.messageId))) { "原消息不存在" }
                    require(saved.role == "user") { "只能提交已保存的用户原消息" }
                    accept(PersistedAssistantMessage(reference, AssistantMessageRole.USER, "person", saved.at, saved.content,
                        saved.attachments.map { AssistantOriginal(it.id.value, it.filename, it.mediaType, it.content.value) }))
                }
            }
        }
        lateinit var host: DesktopSuperAgentWorkspaceHost
        host = DesktopSuperAgentWorkspaceHost(
            binding = binding,
            openSettings = tools.openSettings,
            summaryCards = CardRepositorySummaryCards(cards),
            authority = WorkspaceHostAuthority(
                settings = ::settings,
                grants = { cardGrant(binding.project) },
                checkCurrent = ::checkBinding,
                ticketGrant = { ticket -> ticketGrant(binding, ticket) },
                ticketWorkspaces = { ticket -> ticketWorkspaces.read(ticket.id) ?: emptyList() },
            ),
            sessions = WorkspaceHostSessions(
                gateway = conversations.gateway,
                ingress = ingress,
                attachments = WorkspaceChatAttachments(storage.originals),
                onOpen = { runtime ->
                    val context = Context(runtime, host)
                    check(contexts.putIfAbsent(runtime, context) == null)
                    conversations.standing.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime) { messageId ->
                        reportReply(runtime, binding, messageId)
                    }
                },
                prompt = { runtime, info ->
                    val taskGroups = if (info.role == SessionRole.worker)
                        ticketOfSession(info.id)?.let(runtime.store.tickets::get)
                            ?.let { ticketGrant(binding, it).groups }.orEmpty()
                    else emptySet()
                    composedSessionPrompt(info.role, taskGroups, tools.toolGroupsIn("computer-use")) {
                        contexts.getValue(runtime).services.systemPrompt(info)
                    }
                },
            ),
            storage = WorkspaceHostStorage(
                originals = storage.originals,
                repository = repository,
                toolFactory = factory,
                cardId = { name -> cards.findCards(name).singleOrNull { it.name == name }?.id },
                cardLibrary = cards,
            ),
            diagnostics = WorkspaceHostDiagnostics(
                span = { diagnostic(it) },
                observation = { info, type, value ->
                    diagnostic(info).event("workspace." + type, value)
                    if (info != null && (type == "tool.started" || type == "tool.completed"))
                        conversations.standing?.observe(info, type, value)
                    // Acceptance is the moment the host grants the ticket its one authorization.
                    if (type == "ticket.created") {
                        value.optJSONObject("data")?.optString("ticketId")?.takeIf { it.isNotEmpty() }?.let { id ->
                            ticketGrants.ensure(id) { deriveTicketGrant(binding.project) }
                            // The route call staged the names before the engine started the worker.
                            val runtime = contexts.keys.firstOrNull { it.store.tickets.get(id) != null }
                            val trigger = runtime?.store?.tickets?.get(id)?.origin?.triggerId
                            val staged = trigger?.let(pendingWorkspaces::remove)
                            // A new ticket that named no workspace records an empty list: unplaced, not old.
                            if (staged != null) ticketWorkspaces.write(id, staged)
                            val stagedDeliverables = trigger?.let(pendingDeliverables::remove)
                            if (stagedDeliverables != null) runtime?.store?.saveTicketDeliverables(id, stagedDeliverables)
                            // Who does it is fixed now: the executor the request named, else the default
                            // of its primary workspace (recorded just above), else the settings' one.
                            val ticket = runtime?.store?.tickets?.get(id)
                            val named = trigger?.let(pendingExecutors::remove)?.let(::parseExecutor)
                            if (runtime != null && ticket != null) {
                                if (named != null) runtime.store.saveTicketExecutor(id, named) else host.executorOf(runtime, ticket)
                            }
                        }
                    }
                    tools.tasksChanged()
                },
                hostCause = { sentence -> conversations.standing.expectHostCause(sentence) },
                hostNotice = { sentence -> conversations.standing.deliverHostCause(sentence) },
            ),
            execution = WorkspaceHostExecution(
                platform = execution.platform,
                commandRunner = workspaceCommandRunner(execution.platform),
                protectedRoots = protectedRoots,
                commandAccess = { runtime, request ->
                    checkBinding(binding)
                    val root = File(request.directory).canonicalFile
                    check(root.isDirectory)
                    val ticket = when (request) {
                        is WorkspaceCommandRequest.Prepare ->
                            request.environment["DSH_SUPERAGENT_TICKET"]?.let(runtime.store.tickets::get)
                        is WorkspaceCommandRequest.Verify ->
                            runtime.store.tickets.list().singleOrNull { candidate ->
                                candidate.execution?.directory?.let { execution.platform.executionFile(it).canonicalFile } == root
                            }
                    }
                    val primary = ticket?.let { ticketWorkspaces.read(it.id) }?.firstOrNull()
                        ?.let { name -> settings().agentDirectories.firstOrNull { it.projectId == name } }
                    // The work root itself stays visible so a task can stat every parent; other
                    // tasks' folders below it are masked for this command only.
                    val siblingTasks = taskWorkRoot.listFiles()
                        ?.filter { it.canonicalFile != root } ?: emptyList()
                    val protectedPaths = (beta.protectedRoots(data, config) + siblingTasks).distinct()
                    desktopCommandAccess(emptyList(), root, protectedPaths,
                        stateRoot = File(execution.platform.configDir, "native-workspace"),
                        identityRoot = root,
                        fullAccess = primary?.access == WorkspacePermission.FULL) {
                        checkBinding(binding)
                    }
                },
                io = io,
                workerEnvironment = emptyMap(),
                jobs = null,
                children = null,
                enableShellJobs = true,
                enableSubagents = true,
            ),
            releaseTask = tools.closeTask,
            tools = WorkspaceHostTools(
                orchestration = { runtime, info, signal, onReady -> contexts.getValue(runtime).services.tools(info, signal, onReady) },
                wrap = { runtime, info, offered ->
                    val master = betaHarnessTools(info, offered)
                    if (info.role == SessionRole.orchestrator)
                        TicketDispatchShelf(master, cards, ::authorizedWorkspaces, { host.executors().map { it.id } },
                            stored = { id, field -> if (field == "workspaces") ticketWorkspaces.read(id)
                                else runtime.store.ticketDeliverables(id).takeIf { it.isNotEmpty() } },
                            save = { id, field, value ->
                                if (field == "workspaces") ticketWorkspaces.write(id, value)
                                else runtime.store.saveTicketDeliverables(id, value)
                            },
                            stage = { trigger, field, value ->
                                when (field) {
                                    "workspaces" -> pendingWorkspaces[trigger] = value
                                    "executor" -> pendingExecutors[trigger] = value.single()
                                    else -> pendingDeliverables[trigger] = value
                                }
                            },
                            change = { id, change, value -> runtime.changeTicket(id, change, value).toCompletableFuture().join() })
                    else master
                },
            ),
        )
        return host
    }

    /**
     * The one authorization a session runs under. The main session gets the read-only view; a
     * worker gets the grant persisted when its ticket was accepted, or the migration derivation
     * for a ticket created before this build.
     */
    private fun ticketGrant(binding: DesktopWorkspaceBinding, ticket: Ticket?): TicketGrant =
        WorkspaceStageProbe.measure("ticketGrant") {
            if (ticket == null) {
                val snapshot = settings()
                val search = if (snapshot.webSearchEnabled)
                    setOf(TicketGrant.SEARCH_READ) else emptySet()
                return@measure TicketGrant(workspace = cardGrant(binding.project, snapshot), groups = tools.mcpGroups() + search).readOnly()
            }
            ticketGrants.ensure(ticket.id) {
                // A ticket created before this build has no grant; derive it once with the old gate.
                if (createdBeforeInstalled(ticket.createdAt)) legacyTicketGrant(binding.project)
                else deriveTicketGrant(binding.project)
            }
        }

    private fun createdBeforeInstalled(at: String): Boolean =
        runCatching { java.time.Instant.parse(at).isBefore(grantsInstalledAt) }.getOrDefault(false)

    /** Newly accepted tickets get the executor's groups; members come from the providers. */
    private fun deriveTicketGrant(project: String): TicketGrant {
        val snapshot = settings()
        return TicketGrant(workspace = cardGrant(project, snapshot), groups = TicketGrant.WORKER_GROUPS + tools.mcpGroups())
    }

    /** Old tickets had no capability list, so this keeps the old workspace/tool gate exactly. */
    private fun legacyTicketGrant(project: String): TicketGrant {
        val snapshot = settings()
        val workspace = cardGrant(project, snapshot)
        return TicketGrant.legacy(workspace)
    }

    private inner class Context(val runtime: WorkspaceRuntime, val host: DesktopSuperAgentWorkspaceHost) {
        val binding = host.binding
        @Volatile var ready = false
        private val entries = Any()
        private var calls = 0
        private var retiring = false
        private val drained = CompletableFuture<Unit>()
        private var closeAttempt: CompletableFuture<Unit>? = null
        private val lifecycleTrace = diagnostics.log.span(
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
            warning = diagnostics.warning)
        val services = RuntimeServices(runtime, servicesHost)
        val panel = ManagementApi(SuperAgentRuntimeHttpHost(runtime, services, servicesHost))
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
    }

    override fun wake() { }

    /** The binding resolved for one project, without opening a runtime. */
    internal fun bindingFor(project: String): DesktopWorkspaceBinding = binding(project)

    /** Open (or reuse) the one runtime behind a project. Used by the harness boot tests. */
    internal fun runtimeFor(project: String): WorkspaceRuntime = open(binding(project).workspace).join()

    internal fun hostFor(runtime: WorkspaceRuntime): DesktopSuperAgentWorkspaceHost = contexts.getValue(runtime).host

    /** Why a chat turn cannot reach the master session, if the role models are incomplete. */
    internal fun conversationProblem(runtime: WorkspaceRuntime): String? =
        contexts[runtime]?.host?.roleModelProblem()

    /** The workspace ids whose runtimes this desktop currently owns. */
    internal fun openWorkspaceIds(): Set<String> = contexts.keys.map { it.config.workspace.id }.toSet()

    private fun open(reference: AssistantWorkspaceRef) = manager.runtime(reference).thenApply { runtime ->
        contexts.getValue(runtime).also { it.ready = true }; runtime
    }
    override fun refresh() {
        if (closed.get()) return
        var snapshot: AppSettings? = null
        val current = synchronized(refreshLock) {
            withBindingSnapshot { settings, library ->
                snapshot = settings
                if (closed.get()) return@withBindingSnapshot emptyMap()
                val projects = beta.managedProjects(settings).toSet()
                val bindings = projects.mapNotNull { project ->
                    runCatching { resolveBinding(project, settings, library) }
                        .onFailure { diagnostics.warning("工作区暂不可用：" + project + " (" + it.javaClass.simpleName + ")") }
                        .getOrNull()
                }.associateBy { it.project }
                bindingJournal.retain(projects)
                bindings
            }
        }
        if (closed.get()) return
        snapshot?.let { reconcileWorkspaceAccess(it) }
        synchronized(refreshLock) {
            if (closed.get()) return
            for ((project, previous) in active.toMap()) {
                val context = contexts.values.find { it.binding == previous && it.ready }
                if (current[project] != previous || context != null &&
                    context.host.configured() != context.runtime.sessions.exists(context.runtime.masterId)) {
                    active.remove(project, previous)
                    manager.stopIfOwned(previous).whenComplete { _, failure -> if (failure != null) diagnostics.warning("工作区停止未确认：" + project) }
                }
            }
            for ((project, registered) in current) if (active.putIfAbsent(project, registered) == null)
                open(registered.workspace).whenComplete { _, failure -> if (failure != null) { active.remove(project, registered); diagnostics.warning("工作区启动失败：" + project + " (" + generateSequence(failure) { it.cause }.take(4).joinToString(" <- ") { it.javaClass.simpleName + (it.message?.let { m -> ": " + m.take(160) } ?: "") } + ")") } }
        }
    }
    /** Settings changes wake work here, so a withdrawn folder is cleaned up before the next command. */
    private fun reconcileWorkspaceAccess(snapshot: AppSettings) = synchronized<Unit>(workspaceAccessLock) {
        Files.createDirectories(taskWorkRoot.toPath())
        require(taskWorkRoot.toPath().toRealPath() == taskWorkRoot.toPath()) { "任务草稿根目录不可用" }
        val authorized = WorkspaceAccess.readAll(snapshot, execution.platform::localPath)
            .filterNot { it.root == beta.root.canonicalPath } +
            WorkspaceAccess(taskWorkRoot.path, access = WorkspacePermission.WRITE, excluded = emptyList(), protectGit = true)
        if (reconciledWorkspaceAccess == authorized) return@synchronized
        // A failed reconciliation may have changed the helper's denied roots.
        // Returning to the last successful configuration must run the check again.
        reconciledWorkspaceAccess = null
        val protectedPaths = beta.protectedRoots(data, config)
        // The task work root is not an application private path; a task's own command masks the
        // sibling task folders instead, so every parent of the task directory stays stat-able.
        runCatching {
            execution.platform.workspaceSandbox().reconcile(
                authorized.map { AuthorizedRoot(File(it.root), it.access, it.protectGit) },
                protectedPaths)
        }.onFailure { diagnostics.warning("Windows 工作区权限对账失败：" + it.javaClass.simpleName) }
            .onSuccess { reconciledWorkspaceAccess = authorized }
    }
    private fun restart(registered: DesktopWorkspaceBinding) {
        val retiring = runCatching {
            panelRuntimeLock(registered.project).write {
                checkBinding(registered)
                manager.stop(registered)
            }
        }.getOrElse {
            diagnostics.warning("工作区恢复失败：" + registered.project)
            return
        }
        retiring.thenCompose {
            checkBinding(registered)
            open(registered.workspace)
        }.whenComplete { _, failure -> if (failure != null) diagnostics.warning("工作区恢复失败：" + registered.project) }
    }

    private fun panelRuntimeLock(project: String) =
        panelRuntimeLocks.computeIfAbsent(project) { ReentrantReadWriteLock(true) }
    override fun read(project: String, query: String?, offset: Long): JSONObject {
        require(offset >= 0)
        // A folder row under a hidden global runtime has no tasks of its own. The task list and
        // its counts live on the one 全部任务 row, so a read aimed at a folder is empty, not a
        // reason to open a second runtime.
        if (folderOnly(project)) return JSONObject().put("protocol", "superagent-workspace-v1")
            .put("workspaceIdentity", "").put("workspaceBinding", "")
            .put("tickets", JSONArray()).put("tickets_total", 0)
            .put("waiting", JSONArray()).put("waiting_total", 0)
            .put("offset", offset).put("has_more", false)
        val registered = binding(project)
        val reference = registered.workspace
        val names by lazy { storage.personalCards.list().associate { it.id to it.name } }
        val value = manager.read(reference, query, if (query == null) offset else null) { ticket, items ->
            visibleCards(registered, ticket, items, names)
        }.join()
            .put("protocol", "superagent-workspace-v1")
        checkBinding(registered)
        return value.put("workspaceIdentity",reference.bindingId).put("workspaceBinding",registered.authorizationId)
    }
    /**
     * Counts and the waiting list come from one read-only transaction behind the workspace, not
     * from a UI cache, before any engine starts.
     */
    private fun registeredTaskFacts(registered: DesktopWorkspaceBinding): JSONObject =
        manager.taskFacts(registered).also { facts ->
            val confirmations = tools.pendingConfirmations()
            if (confirmations.length() > 0) {
                val waiting = facts.getJSONArray("waiting")
                for (index in 0 until confirmations.length()) waiting.put(confirmations.getJSONObject(index))
                val counts = facts.getJSONObject("taskCounts")
                counts.put("waiting", counts.getInt("waiting") + confirmations.length())
            }
            checkBinding(registered)
        }
    override fun taskCounts(project: String): JSONObject =
        if (folderOnly(project)) JSONObject()
        else registeredTaskFacts(binding(project)).getJSONObject("taskCounts")

    override fun pendingWork(): JSONArray {
        val items = JSONArray()
        val current = authority.savedSettings()
        for (project in beta.managedProjects(current)) {
            val registered = runCatching { binding(project) }.getOrNull() ?: continue
            val counts = runCatching { manager.taskFacts(registered).getJSONObject("taskCounts") }.getOrNull() ?: continue
            val running = counts.optInt("inProgress", 0)
            if (running > 0) items.put(JSONObject().put("kind", "tasks").put("count", running)
                .put("label", "$running 个任务正在执行"))
        }
        return items
    }

    override fun questions(): JSONArray = JSONArray()
    override fun ask(project: String, turn: String, prompt: String, choices: List<String>, subjectContext: String): JSONObject =
        error("这个 Harness 不接收助手提问")
    override fun answer(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject {
        require(args.keySet() == setOf("confirmation", "decision")) { "确认回答字段无效" }
        val id = args.getString("confirmation")
        val decision = args.getString("decision")
        require(decision == "allow" || decision == "deny") { "确认结果只能是同意或拒绝" }
        val result = tools.answerConfirmation(id, decision)
        if (result.optString("outcome") != "handled") tools.tasksChanged()
        return result
    }
    override fun deliverQueuedAnswers() = Unit

    override fun refreshModelCatalog(): java.util.concurrent.CompletableFuture<Unit> {
        val context = contexts.values.firstOrNull { it.ready && it.binding.project == beta.id }
            ?: return java.util.concurrent.CompletableFuture.completedFuture(Unit)
        return context.host.localModels.refresh(io,context.runtime.lifetime)
    }

    override fun saveRoleModels(request: JSONObject): JSONObject {
        require(request.keys().asSequence().all { it in setOf("project","workspaceId","workspaceBinding","changes") }) { "角色模型请求含未知字段" }
        val project = request.getString("project"); val workspaceId = request.getString("workspaceId")
        val binding = request.getString("workspaceBinding"); val changes = request.getJSONObject("changes")
        require(changes.keys().asSequence().all { it == "assistant" || it == "worker" }) { "角色模型请求只能包含助手和执行者" }
        fun route(method: String, path: String, body: String? = null) = WorkspacePanelRequest.parse(JSONObject()
            .put("project", project).put("workspaceId", workspaceId).put("workspaceBinding", binding)
            .put("method", method).put("path", path).apply { if (body != null) put("body", body) })
        fun panelBody(request: WorkspacePanelRequest): JSONObject {
            val result = panel(request, null); val body = runCatching { JSONObject(result.getString("body")) }.getOrNull()
            check(result.getInt("status") in 200..299) { body?.optString("error")?.takeIf(String::isNotBlank) ?: "角色模型保存失败" }
            return requireNotNull(body)
        }
        val blocks = panelBody(route("GET", "settings")).getJSONObject("blocks")
        data class Change(val role: String, val block: String, val revision: Long, val model: JSONObject?, val oldValue: JSONObject, val value: JSONObject)
        val plan = listOf("assistant","worker").filter { changes.has(it) }.map { role ->
            val block = if (role == "assistant") "eval" else "executor"; val entry = changes.getJSONObject(role)
            require(entry.keys().asSequence().all { it in setOf("revision","selection") }) { "角色模型修改含未知字段" }
            val selection = entry.opt("selection"); val model = when (selection) {
                null, JSONObject.NULL -> null
                is JSONObject -> { require(selection.keys().asSequence().all { it in setOf("provider","model") } && selection.length() == 2) { "角色模型选择格式无效" }
                    val provider = selection.optString("provider"); val name = selection.optString("model")
                    require(provider.isNotBlank() && name.isNotBlank()) { "模型提供方和名称不能为空" }
                    JSONObject().put("provider", provider).put("model", name) }
                else -> error("角色模型选择格式无效")
            }
            val current = blocks.getJSONObject(block)
            require(current.getLong("revision") == entry.getLong("revision")) { "模型设置已在其他窗口修改，请重新读取后再试" }
            val oldValue = JSONObject(current.getJSONObject("value").toString())
            Change(role, block, entry.getLong("revision"), model, oldValue, JSONObject(oldValue.toString()).put("model", model ?: JSONObject.NULL))
        }
        data class Applied(val block: String, val value: JSONObject, val revision: Long)
        val applied = mutableListOf<Applied>()
        fun rollback() { for (item in applied.asReversed()) runCatching { panelBody(route("PUT", "settings/" + item.block,
            JSONObject().put("revision", item.revision).put("value", item.value).toString())) } }
        try {
            for (change in plan) {
                val saved = panelBody(route("PUT", "settings/" + change.block, JSONObject().put("revision", change.revision).put("value", change.value).toString()))
                check(saved.optBoolean("saved") && saved.has("revision")) { "本机模型保存回执无效" }
                applied += Applied(change.block, change.oldValue, saved.getLong("revision"))
            }
            val actual = agentConfiguration(); val roles = actual.optJSONObject("roles") ?: error("无法读回本机角色模型")
            val flags = actual.optJSONObject("roleSettings") ?: error("无法读回本机角色模型标记")
            for (change in plan) {
                val role = roles.optJSONObject(change.role) ?: error("读回的角色模型缺失")
                val flag = flags.optJSONObject(change.role) ?: error("读回的角色模型标记缺失")
                if (change.model == null) require(!flag.optBoolean("override")) { "读回的本机模型选择与保存不符" }
                else require(flag.optBoolean("override") && role.optString("provider") == change.model.optString("provider") &&
                    role.optString("model") == change.model.optString("model") && role.optBoolean("configured")) { "读回的本机模型选择与保存不符" }
            }
            return actual
        } catch (failure: Throwable) { rollback(); throw failure }
    }
    override fun agentConfiguration(): JSONObject {
        val context = contexts.values.firstOrNull { it.ready && it.binding.project == beta.id }
        val env = System.getenv()
        val enabled = LocalAgentEnvironment.enabled(beta.id,env)
        val agents = LocalAgent.entries.map { agent ->
            val installed = agent.executable(env) != null
            val models = context?.host?.localModels
            JSONObject().put("id",agent.name.lowercase()).put("name",agent.label)
                .put("installed",installed).put("enabled",installed && enabled)
                .put("provider",models?.forAgent(agent.name.lowercase())?.provider)
        } + com.mindtravel.reduction.app.desktopcommon.host.installedSubscriptionModelPlugins.mapNotNull { plugin ->
            val bound = plugin.bind(beta.id)
            val id = bound.agent ?: return@mapNotNull null
            val models = context?.host?.localModels
            val reason = when {
                !bound.installed -> bound.unavailable
                else -> models?.forAgent(id)?.unavailableReason().orEmpty()
            }
            JSONObject().put("id",id).put("name",bound.agentLabel)
                .put("installed",bound.installed).put("enabled",bound.installed && enabled)
                .put("provider",bound.provider).put("available",bound.installed && reason.isEmpty())
                .put("reason",reason)
        }
        val status = context?.host?.roleStatus(context.runtime)
        return JSONObject().put("tools",JSONArray(agents))
            .put("models",context?.host?.localModels?.choices() ?: JSONArray())
            .put("workspace",context?.binding?.let { JSONObject().put("project",it.project)
                .put("workspaceId",it.workspace.id).put("workspaceBinding",it.authorizationId) })
            .put("roles",status?.optJSONObject("roles"))
            .put("roleSettings",status?.optJSONObject("settings"))
            .put("executors",JSONArray(context?.host?.executors().orEmpty().map { JSONObject().put("id",it.id).put("label",it.label) }))
    }

    override fun conversation(): ChatEngine? {
        val host = conversationHost ?: return null
        return host.engine {
            val runtime = runtimeFor(DesktopBetaWorkspace.ID)
            host.relay.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
            BetaConversationRuntime(runtime.masterId, runtime.sessions, runtime,
                conversationProblem(runtime), workspaces = masterWorkspaces())
        }
    }

    /**
     * The person's folders, separate from the runtimes this harness keeps open. A hidden global
     * runtime contributes one 全部任务 row with the four counts and no folder of its own; the
     * person's folders carry their permission only. The old harness keeps one row with counts per
     * folder exactly as before.
     */
    override fun workspaces(): JSONObject {
        val current = authority.savedSettings()
        val managed = beta.managedProjects(current).toSet()
        val listed = beta.listedProjects(current)
        val directories = beta.effectiveSettings(current).agentDirectories
            .filter { it.projectId.isNotBlank() }.associateBy { it.projectId }
        fun row(project: String, name: String, directory: AgentDirectory?, allTasks: Boolean,
                folderOnly: Boolean): JSONObject {
            val registered = if (folderOnly) null else runCatching { binding(project) }.getOrNull()
            val facts = registered?.let { runCatching { registeredTaskFacts(it) }.getOrNull() }
            val available = directory?.let {
                runCatching { execution.platform.localPath(it.path).isDirectory }.getOrDefault(false)
            } ?: false
            return JSONObject().put("project", project).put("name", name)
                .put("scope", registered?.authorizationId.orEmpty())
                .put("writable", directory?.writable ?: false)
                .put("access", directory?.access?.wire ?: "read")
                .put("available", available || registered != null)
                .put("taskCounts", facts?.getJSONObject("taskCounts") ?: JSONObject.NULL)
                .apply { if (allTasks) put("waiting", facts?.getJSONArray("waiting") ?: JSONArray()) }
                .apply { if (allTasks) put("allTasks", true) }
                .apply { if (folderOnly) put("folderOnly", true) }
        }
        val rows = ArrayList<JSONObject>()
        for (project in listed) {
            val directory = directories[project] ?: continue
            rows += row(project, project, directory, allTasks = false, folderOnly = project !in managed)
        }
        for (project in managed.filter { it !in listed }) {
            rows += row(project, if (project == beta.id) "全部任务" else project,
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
    /**
     * The task panel's coding-assistant sessions, only to look at, with the executors a ticket can be
     * handed to; and the person's hand-over of a ticket to another executor. A phone may only look.
     */
    override fun taskView(action: String, args: JSONObject, paired: Boolean): Any? = when (action) {
        "agent-sessions" -> {
            val signal = com.mindtravel.reduction.runtime.api.CancelSignal()
            when (args.optString("action")) {
                "list" -> agentSessions.list(signal).put("executors", JSONArray(betaHost()?.executors().orEmpty().map {
                    JSONObject().put("id", it.id).put("label", it.label) }))
                "read" -> agentSessions.read(args.optString("id").ifBlank { throw IllegalArgumentException("请指定会话编号") },
                    args.optInt("limit", 20), signal)
                else -> throw IllegalArgumentException("编程助手会话只能列出或查看")
            }
        }
        "reassign" -> {
            require(!paired) { "请在电脑上给任务换人" }
            val registered = binding(args.getString("project"))
            val runtime = open(registered.workspace).join()
            checkBinding(registered)
            val choice = contexts.getValue(runtime).host.executors().firstOrNull { it.id == args.getString("executor") }
                ?: throw IllegalArgumentException("这个执行者现在不可用")
            runtime.reassign(args.getString("id"), choice.executor).join()
            tools.tasksChanged()
            JSONObject().put("ok", true).put("ticket", args.getString("id")).put("executor", choice.id)
        }
        else -> null
    }

    private fun betaHost() = contexts.values.firstOrNull { it.ready && it.binding.project == beta.id }?.host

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
        tools.tasksChanged()
        return result
    }
    override fun openFolder(project: String) {
        // A folder row opens the person's saved directory directly; it does not need a runtime.
        if (folderOnly(project)) {
            val directory = requireNotNull(settings().agentDirectories.singleOrNull { it.projectId == project }) {
                "工作区未绑定"
            }
            val root = execution.platform.localPath(directory.path).canonicalFile
            require(root.isDirectory) { "工作区目录不可用" }
            execution.platform.openFolder(root)
            return
        }
        execution.platform.openFolder(binding(project).root)
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) timer.shutdown()
        manager.shutdown().join()
        CompletableFuture.allOf(*contexts.values.map { it.finishClose() }.toTypedArray()).join()
        synchronized(bindingLock) { bindingJournal.close() }
        conversations.standing?.close()
        io.shutdown()
        check(io.awaitTermination(10, TimeUnit.SECONDS) && timer.awaitTermination(10, TimeUnit.SECONDS)) { "Desktop workspace I/O did not stop" }
    }
}
