package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.agentcompany.WorkspaceResultRouting
import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.*
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.core.workflow.WorkspaceResultRef
import com.mindtravel.reduction.data.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.diagnostics.DiagnosticLog
import com.mindtravel.reduction.feature.article.PublicCardPrivacy
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.data.HistoryRepository
import com.mindtravel.reduction.feature.chat.ui.Conversation
import com.mindtravel.reduction.model.chat.ChatGateway
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.personal.*
import com.mindtravel.reduction.superagent.app.*
import com.mindtravel.reduction.superagent.app.http.ManagementApi
import com.mindtravel.reduction.superagent.assistant.*
import com.mindtravel.reduction.superagent.assistant.AssistantTools as WorkspaceAssistantTools
import com.mindtravel.reduction.superagent.core.*
import com.mindtravel.reduction.superagent.executor.ticketOfSession
import com.mindtravel.reduction.superagent.infra.Health
import com.mindtravel.reduction.superagent.infra.TextLimits
import com.mindtravel.reduction.superagent.policy.*
import com.mindtravel.reduction.superagent.sources.SourceChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.text.Collator
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Short device authorization gates; never wait for a Runtime future inside one. */
internal interface DesktopPeerAuthority {
    fun current(): String?
    fun <T> withCurrent(action: (String?) -> T): T
}

/** Actual Desktop assembly. No old Chief office, task ledger or execution scheduler is constructed here. */
internal class DesktopSuperAgent(
    private val data: File,
    private val config: File,
    private val settings: () -> AppSettings,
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
    private val warning: (String) -> Unit
) : AutoCloseable {
    private val io = Executors.newCachedThreadPool { task -> java.lang.Thread(task, "superagent-desktop-io").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { task -> java.lang.Thread(task, "superagent-delivery").apply { isDaemon = true } }
    private val contexts = ConcurrentHashMap<WorkspaceRuntime, Context>()
    private val repositories = ConcurrentHashMap<String, CardRepository>()
    private val active = ConcurrentHashMap<String, DesktopWorkspaceBinding>()
    private val panelRuntimeLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val closed = AtomicBoolean()
    private val refreshLock = Any()
    private val bindingLock = Any()
    private val bindingJournal = DesktopWorkspaceRegistry(File(data, "native-runtime/workspace-bindings.sqlite3"))
    private val manager = DesktopWorkspaces(File(data, "native-runtime"), ::createHost,
        { SuperAgentSettings(sources = mapOf("assistant" to SourceInstance(true, emptyMap())),
            policy = PolicyConfig(sources = mapOf("assistant" to SourcePolicy(allowed = listOf(AllowedSender("person")))))) }, io)
    private val resultRouting = WorkspaceResultRouting(manager::read,
        mapOf(WorkspaceAssistantTools.HARNESS_ID to manager::readReference))

    // Settings changes and delivery events wake work directly. Keep a slower recovery pass for missed events.
    init { timer.scheduleWithFixedDelay({ runCatching {
        DesktopStartupTiming.measure("periodicRefresh") { refresh() }
        DesktopStartupTiming.measure("periodicWake") { wake() }
    }.onFailure { warning("工作区刷新失败：" + it.javaClass.simpleName) } }, 30, 30, TimeUnit.SECONDS) }
    // Delivery and tool authorization can enter from a personal-library transaction.
    // Always acquire that transaction before the registration lock.
    private fun <T> withBindingSnapshot(action: (AppSettings, String) -> T): T = originals.transaction {
        synchronized(bindingLock) { action(settings(), libraryId.value) }
    }

    private fun binding(project: String): DesktopWorkspaceBinding =
        withBindingSnapshot { settings, library -> resolveBinding(project, settings, library) }

    private fun resolveBinding(project: String, current: AppSettings, library: String): DesktopWorkspaceBinding {
        val directory = requireNotNull(current.agentDirectories.singleOrNull { it.projectId == project }) { "工作区未绑定" }
        val root = DesktopRuntime.localPath(directory.path).canonicalFile
        require(root.isDirectory) { "工作区目录不可用" }
        val grant = WorkflowPolicy.cardGrant(project)
        val fileKey = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java).fileKey()?.toString().orEmpty()
        val legacyFingerprint = key("superagent-workspace-v1", library, project, root.path, fileKey, directory.writable.toString(),
            grant.personal.toString(), grant.usePersonalCards.toString(), grant.card.sorted().joinToString(","),
            grant.cardNames?.let { JSONArray(it.sorted()).toString() } ?: "all", grant.denyTools.sorted().joinToString(","))
        val access=requireNotNull(WorkspaceDirectoryAccess.read(project,current))
        val fingerprint=key(legacyFingerprint,JSONArray(access.excluded).toString())
        val registered=bindingJournal.resolve(library,project,root,fingerprint,legacyFingerprint)
        return DesktopWorkspaceBinding(project,registered.workspace,root,library,registered.authorizationId,registered.stateDirectoryName)
    }
    fun scope(project: String): String = runCatching { binding(project).authorizationId }.getOrDefault("")
    private fun checkBinding(expected: DesktopWorkspaceBinding) {
        check(!closed.get() && binding(expected.project) == expected) { "工作区、卡库或授权已变化" }
    }
    private fun cardRepository(binding: DesktopWorkspaceBinding): CardRepository {
        if (WorkflowPolicy.cardGrant(binding.project).usePersonalCards) return personalCards
        // Preserve the existing workspace card libraries; only the task engine gets a new store.
        val id = BlobHash.of(JSONArray(listOf(binding.project, binding.root.canonicalPath)).toString().toByteArray()).value
        return repositories.computeIfAbsent(id) {
            val folder = File(data, "workspace-chiefs/card-libraries/" + id)
            CardRepository(PersonalStore(JdbcLedger(File(folder, "work.sqlite3"))), File(folder, "cards"))
        }
    }
    private fun createHost(reference: AssistantWorkspaceRef): SuperAgentWorkspaceHost {
        val binding = binding(reference.id)
        require(binding.workspace == reference) { "工作区绑定已变化" }
        val cards = cardRepository(binding)
        val contextsForLogs = ConcurrentHashMap<String, DiagnosticContext>()
        fun diagnostic(info: SessionInfo?) = contextsForLogs.computeIfAbsent(info?.id ?: "workspace") {
            diagnostics.context("superagent-" + key(binding.libraryId, reference.id, reference.bindingId, it),
                "workspace", JSONObject().put("workspaceId", reference.id).put("workspaceBinding", reference.bindingId).putOpt("sessionId", info?.id))
        }
        val ingress = object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                                   accept: (PersistedAssistantMessage) -> T): T {
                checkBinding(binding); require(workspace == binding.workspace)
                return originals.transaction {
                    require(libraryId.value == reference.libraryId && reference.conversationId == SuperAgentWorkspaceHost.CONVERSATION)
                    val saved = requireNotNull(message(MessageId(reference.messageId))) { "原消息不存在" }
                    require(saved.role == "user") { "只能提交已保存的用户原消息" }
                    accept(PersistedAssistantMessage(reference, AssistantMessageRole.USER, "person", saved.at, saved.content,
                        saved.attachments.map { AssistantOriginal(it.id.value, it.filename, it.mediaType, it.content.value) }))
                }
            }
        }
        lateinit var host: SuperAgentWorkspaceHost
        host = SuperAgentWorkspaceHost(binding, settings, { WorkflowPolicy.cardGrant(binding.project) }, ::checkBinding,
            originals, ingress, gateway, cards, CardFiles(cards, File(data, "exports"), privacy), cardSources, listOf(data, config),
            conversation = { runtime ->
                val context = Context(runtime, host)
                check(contexts.putIfAbsent(runtime, context) == null)
                context.channel
            },
            prompt = { runtime, info -> contexts.getValue(runtime).services.systemPrompt(info) },
            orchestrationTools = { runtime, info, signal -> contexts.getValue(runtime).services.tools(info, signal) },
            commandAccess = { runtime, _ ->
                checkBinding(binding)
                val saved = runtime.store.settings().executor
                val root = if (saved.directory.isEmpty()) File(runtime.config.stateDirectory, "work") else host.executionDirectory(saved.directory)
                check(root.isDirectory)
                require(!binding.root.toPath().startsWith(data.canonicalFile.toPath()) && !binding.root.toPath().startsWith(config.canonicalFile.toPath()))
                val mounts = listOf(WorkspaceCommandMount(binding.root, settings().agentDirectories.single { it.projectId == binding.project }.writable),
                    WorkspaceCommandMount(root.canonicalFile, true)).distinctBy { it.directory }
                val excluded = listOf(data, config).map(File::getCanonicalFile).filter { protected -> mounts.any { protected.toPath().startsWith(it.directory.toPath()) } }
                require(excluded.none { root.toPath().startsWith(it.toPath()) }) { "准备目录与受保护的应用资料重叠，请使用更具体的工作区目录" }
                WorkspaceCommandAccess(mounts, excluded, checkCurrent = { checkBinding(binding) })
            },
            io = io, workerEnvironment = emptyMap(), jobs = null, children = null,
            diagnostic = { diagnostic(it) },
            observation = { info, type, value -> diagnostic(info).event("workspace." + type, value) },
            validateImText = TextLimits::checkedImText, enableShellJobs = true, enableSubagents = true)
        return host
    }

    private inner class Context(val runtime: WorkspaceRuntime, val host: SuperAgentWorkspaceHost) {
        val binding = host.binding
        val pumping = AtomicBoolean()
        @Volatile var ready = false
        private val entries = Any()
        private var calls = 0
        private var retiring = false
        private val drained = CompletableFuture<Unit>()
        private var closeAttempt: CompletableFuture<Unit>? = null
        private val confirmationHealth = runtime.board.claim("assistant-confirmations")
        private val servicesHost = SuperAgentRuntimeServicesHost(runtime, host,
            workerPrompt = { info ->
                val work = host.executionDirectory(info.directory)
                val paths = listOf(File(binding.root, "AGENTS.md"), File(work, "AGENTS.md")).distinctBy { it.canonicalPath }
                paths.filter { it.isFile }.joinToString("\n\n") { file ->
                    checkBinding(binding); "Repository instructions (" + file.name + "):\n" + file.readText()
                }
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
            JdbcSqliteDatabase(File(runtime.config.stateDirectory, "conversation-delivery.sqlite3")),
            object : ConversationDeliveryHost {
                override val lifetime get() = runtime.lifetime
                override fun <T> authorized(scope: ConversationDeliveryScope, access: ConversationDeliveryAccess, action: () -> T): T =
                    peer.withCurrent { phone -> synchronized(settingsLock) {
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
                    } }
                override fun channelAllowed(scope: ConversationDeliveryScope, route: ConversationDeliveryRoute): Boolean =
                    runCatching { checkScope(scope); route.targetSource == SuperAgentConversationDelivery.DESKTOP || route.targetSource == peer.current() }.getOrDefault(false)
                override fun <T : Any> withCurrentOutbound(message: OutboundMessage, action: () -> T): T? = runtime.store.atomic {
                    val current = runtime.store.receipts.get(message.id)
                    if (current?.status == "pending" && current.message.toJson().similar(message.toJson())) action() else null
                }
                override fun counterpart(scope: ConversationDeliveryScope, recipient: String): String? =
                    if (recipient == SuperAgentConversationDelivery.DESKTOP) peer.current() else SuperAgentConversationDelivery.DESKTOP.takeIf { recipient == peer.current() }
                override fun desktop(scope: ConversationDeliveryScope) = ConversationDeliveryDesktop(conversation(), history())
                override fun wake(scope: ConversationDeliveryScope) = this@DesktopSuperAgent.wake()
                override fun observe(scope: ConversationDeliveryScope, type: String, value: JSONObject) {
                    diagnostics.context("superagent-delivery-" + key(scope.workspaceId, scope.bindingId), "workspace.delivery",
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
            override fun allowed(address: Map<String, String>, config: NativeData) = entry { delivery.allowed(address, config) }
            override fun send(message: OutboundMessage): CompletionStage<SendResult> {
                if (!runtime.isResultReply(message) || entry { delivery.wasQueued(message.id) })
                    return entry { delivery.send(message) }
                return CompletableFuture.supplyAsync({ entry { prepareAssistantSummary(message) } },io)
                    .thenCompose { summary -> entry { delivery.send(message,summary) } }
            }
            override fun link(address: Map<String, String>, links: Map<String, String>) = entry { delivery.link(address, links) }
        }
        private fun prepareAssistantSummary(message: OutboundMessage): String? {
            runtime.lifetime.ensureActive()
            if (!delivery.maySummarize(message)) return null
            val reference = message.channel.address
            val origin = originals.transaction {
                require(libraryId.value==binding.libraryId && reference["libraryId"]==binding.libraryId)
                message(MessageId(reference.getValue("originMessageId")))?.takeIf {
                    it.role=="user" && it.at.toString()==reference["originAt"]
                }?.content
            } ?: return null
            val context = diagnostics.context("superagent-summary-" + key(binding.workspace.id,message.id),"workspace.summary",
                JSONObject().put("workspaceId",binding.workspace.id).put("deliveryId",delivery.deliveryId(message.id)))
            return try {
                com.mindtravel.reduction.feature.chat.model.summarizeChiefReply(gateway,settings(),origin,message.text,context,runtime.lifetime)
                    .takeIf { it.isNotBlank() && it!=message.text }
                    ?.let(TextLimits::checkedImText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                context.event("workspace.summary.unavailable",JSONObject().put("errorType",error.javaClass.simpleName))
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
            runtime.stop().thenCompose { drained }.whenComplete { _, failure ->
                if (failure != null) result.completeExceptionally(failure)
                else try {
                    delivery.close();contexts.remove(runtime, this);result.complete(Unit)
                } catch (error: Throwable) { result.completeExceptionally(error) }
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

    fun wake() { if (!closed.get()) contexts.values.forEach { it.pump() } }
    private fun open(reference: AssistantWorkspaceRef) = manager.runtime(reference).thenApply { runtime ->
        contexts.getValue(runtime).also { it.ready = true; it.pump() }; runtime
    }
    fun refresh() {
        if (closed.get()) return
        synchronized(refreshLock) {
            val current = withBindingSnapshot { snapshot, library ->
                if (closed.get()) return@withBindingSnapshot emptyMap()
                val projects = snapshot.agentDirectories.map { it.projectId }.filter(String::isNotBlank).toSet()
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
    fun assistant(origin: ChiefDispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                  target: String = SuperAgentConversationDelivery.DESKTOP, notify: Boolean = true,
                  authority: PhoneWorkspaceAuthorization? = null): AssistantToolsBinding {
        if (origin == null) return AssistantToolsBinding(emptyList(), { it })
        val reference = AssistantMessageRef(requireNotNull(origin.libraryId), requireNotNull(origin.conversationId), origin.messageId)
        val bound=access.bindings.map { (directory, scope) ->
            binding(directory.projectId).also { require(it.authorizationId==scope) { "工作区授权已变化" } }
        }
        val choices = bound.map { AssistantWorkspaceChoice(it.project,it.workspace) }
        fun maySubmit(project: String): Boolean = WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task") &&
            WorkflowPolicy.workspace(project).let { it.permitsTool("delegate_task") && it.permitsTool("send_request") }
        fun check(workspace: AssistantWorkspaceRef) {
            require(choices.any { it.workspace == workspace })
            checkBinding(bound.single { it.workspace==workspace })
            require(AssistantWorkspaceAccess.resolve(settings(), ::scope) == access) { "工作区授权已变化" }
            require(originals.libraryId.value == reference.libraryId)
        }
        fun <T> authorized(workspace: AssistantWorkspaceRef, action: () -> T): T {
            fun perform(): T = peer.withCurrent { current -> synchronized(settingsLock) {
                require(target == SuperAgentConversationDelivery.DESKTOP || target == current) { "原消息设备授权已变化" }
                check(workspace); action()
            } }
            return if (authority == null) perform() else authority.withCurrent(::perform)
        }
        return WorkspaceAssistantTools(reference, choices, object : AssistantToolsHost {
            override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef): AssistantSubmission {
                authorized(workspace) { require(maySubmit(workspace.id)) { "当前工作区不允许接收新需求" } }
                val runtime = open(workspace).join()
                val context = contexts.getValue(runtime)
                val trusted = object : AssistantIngressHost {
                    override fun <T> withAuthorizedMessage(bound: AssistantWorkspaceRef, requested: AssistantMessageRef,
                                                           accept: (PersistedAssistantMessage) -> T): T = authorized(workspace) {
                        require(maySubmit(workspace.id)) { "工作区接收权限已撤销" }
                        context.host.assistantIngress.withAuthorizedMessage(bound, requested) { saved ->
                            require(saved.atMillis == origin.at && saved.originals.map {
                                com.mindtravel.reduction.core.workflow.ChiefAttachment(it.id, it.name, it.mediaType, it.sha256)
                            } == origin.attachments) { "原消息时间或附件清单已变化" }
                            context.entry { context.delivery.registerOriginal(ConversationDeliveryRoute(requested, saved.atMillis, target, turn)) }
                            accept(saved)
                        }
                    }
                }
                val receipt = runtime.submitAssistant(reference, trusted).join()
                wake()
                return AssistantSubmission(receipt, notify && receipt.received != AssistantReceiveResult.filtered)
            }
            override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject {
                authorized(workspace) {}
                val result = resultRouting.read(workspace, query, reference).join()
                return authorized(workspace) { result }
            }
        }).binding.let { bound ->
            val projects = choices.map { it.project }.filter(::maySubmit)
            bound.copy(tools = bound.tools.mapNotNull { tool ->
                if (tool.spec.name != WorkspaceAssistantTools.SEND_REQUEST) tool
                else if (projects.isEmpty()) null
                else object : ChatTool by tool {
                    override val spec = tool.spec.copy(parameters = tool.spec.parameters.map {
                        if (it.name == "project") it.copy(choices = projects) else it
                    })
                }
            })
        }
    }
    fun pending(source: String): JSONArray = JSONArray().apply {
        contexts.values.filter { it.ready && !it.runtime.lifetime.isCancelled }.forEach { context ->
            val rows = context.entry { context.delivery.pending(source) }
            for (index in 0 until rows.length()) put(rows.getJSONObject(index))
        }
    }

    private fun attentionRoute(context: Context, ticket: Ticket): ConversationDeliveryRoute? {
        val attention = ticket.attention ?: return null
        val triggers = context.runtime.store.triggers
        // Match the Core's reply routing order for the current question.
        val channel = attention.triggerId?.let(triggers::get)?.channel
            ?: triggers.get(ticket.origin.triggerId)?.channel ?: ticket.channels.firstOrNull() ?: return null
        if (channel.source != AssistantIngress.SOURCE) return null
        val route = context.delivery.originalRoute(channel.address) ?: return null
        val thread = AssistantIngress.thread(route.reference)
        if (thread.id != channel.thread) return null
        val subscribed = context.runtime.store.threads.get(threadKey(thread))
        if (subscribed == null || ticket.id !in subscribed.subscriptions || ticket.id in subscribed.context.orEmpty()) return null
        return route
    }

    private fun attentionAnswerId(runtime: WorkspaceRuntime, ticket: String, version: String) =
        "attention-answer-" + key("attention-input", runtime.config.workspace.bindingId, ticket, version)

    internal fun attentionQuestions(): List<JSONObject> =
        settings().agentDirectories.filter { it.projectId.isNotBlank() }.map { directory ->
            binding(directory.projectId)
        }.flatMap { bound ->
            val runtime = open(bound.workspace).join()
            runtime.command {
                val context = contexts.getValue(runtime)
                runtime.store.tickets.open().mapNotNull { ticket ->
                    val question = ticket.attention ?: return@mapNotNull null
                    val version = "attention-" + question.id
                    val id = attentionAnswerId(runtime, ticket.id, version)
                    if (runtime.store.get("archived:$id") == true || attentionRoute(context, ticket) == null) return@mapNotNull null
                    val ref = AssistantMessageRef(bound.libraryId, SuperAgentWorkspaceHost.CONVERSATION, id)
                    if (runtime.store.triggers.get(AssistantIngress.triggerId(ref)) != null) return@mapNotNull null
                    JSONObject().put("project", bound.project).put("order", ticket.id).put("version", version)
                        .put("kind", "input").put("subject", "chief").put("title", ticket.title).put("text", question.question)
                }
            }.join().also { checkBinding(bound) }
        }

    internal fun answerAttention(args: JSONObject, origin: String, authority: PhoneWorkspaceAuthorization?): JSONObject {
        val bound = binding(args.getString("project"))
        val ticketId = args.getString("order")
        val version = args.getString("version")
        val note = args.optString("note").trim()
        val decision = args.getString("decision")
        require(decision == "archive" && note.isEmpty() || decision == "input" && note.length in 1..2000)
        val runtime = open(bound.workspace).join()
        val context = contexts.getValue(runtime)
        runtime.receiveFromSource { receive ->
            fun perform() = peer.withCurrent { phone -> synchronized(settingsLock) {
                require(origin.isEmpty() || origin == phone) { "手机授权已变化" }
                checkBinding(bound)
                val id = attentionAnswerId(runtime, ticketId, version)
                val ref = AssistantMessageRef(bound.libraryId, SuperAgentWorkspaceHost.CONVERSATION, id)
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
                    val ticket = requireNotNull(runtime.store.tickets.get(ticketId)?.takeIf(::liveTicket)) { "任务已变化" }
                    val attention = requireNotNull(ticket.attention) { "问题已变化" }
                    require(version == "attention-" + attention.id &&
                        (!args.has("questionText") || args.getString("questionText") == attention.question)) { "问题已变化" }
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
                        context.delivery.registerOriginal(ConversationDeliveryRoute(ref, saved.at, route.targetSource, route.turn))
                        val receipt = AssistantIngress(bound.workspace, context.host.assistantIngress, receive).submit(ref)
                        check(ticketId in runtime.store.triggers.disposition(receipt.triggerId)?.fanout.orEmpty()) {
                            "当前 Source 没有把回答送入该任务"
                        }
                    }
                }
                JSONObject().put("ok", true)
            } }
            if (authority == null) perform() else authority.withCurrent(::perform)
        }.join()
        if (decision == "input") conversation().reloadPersonalMessages()
        wake()
        return JSONObject().put("ok", true)
    }
    fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean =
        contexts.values.filter { it.ready && !it.runtime.lifetime.isCancelled }.any { context ->
            context.entry { context.delivery.acknowledge(source, id, receipt) }
        }.also { if (it) wake() }
    fun read(project: String, query: String? = null, offset: Long = 0): JSONObject {
        require(offset >= 0)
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
                    val id = com.mindtravel.reduction.superagent.executor.workerSessionId(ticket.id)
                    ticketCard(ticket).put("resultReference",reference.superAgentResultRef("ticket/${ticket.id}/result").toJson())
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
    fun workspaces(): JSONObject = JSONObject().put("protocol", "superagent-workspace-v1").put("workspaces", JSONArray(
        settings().agentDirectories.filter { it.projectId.isNotBlank() }.map { directory -> JSONObject()
            .put("project", directory.projectId).put("name", directory.projectId).put("scope", scope(directory.projectId))
            .put("writable", directory.writable) }))
    fun panel(request: WorkspacePanelRequest, phone: PhoneWorkspaceAuthorization? = null): JSONObject {
        val registered = binding(request.project)
        fun authorize() {
            checkBinding(registered)
            require(request.workspaceId == registered.workspace.id && request.authorizationId == registered.authorizationId) {
                "工作区绑定或授权已变化"
            }
        }
        val authority = object : SettingsAuthority {
            override fun <T> withCurrent(action: () -> T): T {
                fun run() = peer.withCurrent { synchronized(settingsLock) { authorize(); action() } }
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
            val response = contexts.getValue(runtime).panel.handle(request.request, invocation).toCompletableFuture().join()
            authority.withCurrent {
                JSONObject().put("workspaceId", registered.workspace.id).put("workspaceBinding", registered.authorizationId)
                    .put("status", response.status).put("body", response.jsonText())
            }
        }
    }
    fun change(project: String, id: String, action: String, expectedScope: String? = null,
               authority: PhoneWorkspaceAuthorization? = null): JSONObject {
        val registered = binding(project)
        val reference = registered.workspace
        require(expectedScope == null || expectedScope == registered.authorizationId) { "工作区绑定已变化" }
        val runtime = open(reference).join()
        return runtime.peopleCommand { engine ->
            fun perform(): JSONObject = peer.withCurrent { synchronized(settingsLock) {
                checkBinding(registered)
                when (action) {
                    "cancel" -> engine.stopTicket(id)
                    "retry", "resume" -> engine.retryTicket(id)
                    else -> error("未知工作区操作")
                }
                JSONObject().put("ok", true).put("ticket", id)
            } }
            if (authority == null) perform() else authority.withCurrent(::perform)
        }.join()
    }
    fun openFolder(project: String) = DesktopCompanyPlatform().openFolder(binding(project).root)
    override fun close() {
        if (closed.compareAndSet(false, true)) timer.shutdown()
        manager.shutdown().join()
        CompletableFuture.allOf(*contexts.values.map { it.finishClose() }.toTypedArray()).join()
        synchronized(bindingLock) { bindingJournal.close() }
        io.shutdown()
        check(io.awaitTermination(10, TimeUnit.SECONDS) && timer.awaitTermination(10, TimeUnit.SECONDS)) { "Desktop workspace I/O did not stop" }
    }
}
