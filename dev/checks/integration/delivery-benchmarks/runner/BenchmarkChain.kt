package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopSuperAgent
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.app.desktopcommon.host.ProfileTemplate
import com.mindtravel.reduction.app.desktopsuperagent.host.SuperAgentTools
import com.mindtravel.reduction.app.desktopsuperagent.host.desktopSuperAgentHarness
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentConversationDelivery
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.model.DiagnosticChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The benchmark has no plugin switches; it only needs the installed search plugin to be reachable. */
private class BenchmarkToolPlugins(config: File) : CompanyToolPlugins {
    override val packages = CapabilityPackages(config)
    override fun permits(tool: String): Boolean = true
    override fun registerNativeTools(catalog: CompanyToolCatalog) = Unit
}

/**
 * The desktop SuperAgent chain exactly as the host assembles it: one Conversation as the chat entry,
 * the DesktopSuperAgent workspace host behind it, and the real DeepSeek transport underneath.
 * Only the platform-specific UI, audio and phone pairing are left out.
 */
internal class BenchmarkChain(
    root: File,
    private val projectId: String,
    private val template: File,
    private val key: String,
) : AutoCloseable {
    val data = File(root, "data").apply { mkdirs() }
    val config = File(root, "config").apply { mkdirs() }
    val workspace = File(root, "workspace").apply { mkdirs() }
    /** Where the desktop keeps its built-in personal workspace. */
    val personalRoot get() = File(data.parentFile, data.name + "-personal-workspace")
    val log = DiagnosticLog(File(data, "diagnostics"), "delivery-benchmark", freeSpace = { Long.MAX_VALUE })
    val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
    val cards = CardRepository(store, File(data, "cards"))
    val history = HistoryRepository(store, File(data, "context")) { log }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val gateway = DiagnosticChatGateway(CompletionsGateway(
        ModelHttp(baseUrl = ModelPlugins.defaultBase("deepseek")).withoutRedirects()))
    private val errors = CopyOnWriteArrayList<String>()
    private val deliveries = CopyOnWriteArrayList<Delivery>()
    private val closed = AtomicBoolean()
    val modelRequests = AtomicInteger()
    private val answered = AtomicInteger()
    /** Everything said down the speech channel, kept so a live turn can be judged on what it said. */
    val speech = RecordingSpeech()

    @Volatile
    var settings = ProfileTemplate.settings(template, key).copy(
        agentDirectories = listOf(AgentDirectory(workspace.path, writable = true, projectId = projectId)),
    )
    /**
     * The benchmark profile is throwaway, so the credential is sealed with a local identity rather
     * than the desktop's per-machine key. It never leaves the isolated profile or reaches an artefact.
     */
    private val integrationConfig = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
    private val toolPlugins = BenchmarkToolPlugins(config)
    private val superAgentTools by lazy { SuperAgentTools(integrationConfig, toolPlugins) { settings } }

    private val simulatedUser = checkNotNull(com.mindtravel.reduction.runtime.api.settings.ModelPlugins.provider("deepseek"))
    private val simulatedUserModel get() = simulatedUser.defaultModel
    private val simulatedUserBase get() = simulatedUser.defaultBaseUrl

    /** Which task harness this run assembles; blank in Gradle follows the shipped desktop default. */
    val harnessId = selectedHarness()
    val beta get() = harnessId == BETA_HARNESS

    lateinit var conversation: Conversation
    /** The old harness is still assembled by hand; beta comes through its plugin. */
    private var owner: DesktopSuperAgent? = null
    lateinit var taskHarness: DesktopTaskHarness

    private val events = object : EventSink {
        override fun emit(event: NativeEvent) = Unit
        override fun onError(id: String, message: String) { errors.add(message) }
    }

    private val peer = object : DesktopPeerAuthority {
        override fun current(): String? = null
        override fun <T> withCurrent(action: (String?) -> T): T = action(null)
    }

    init {
        // The benchmark profile starts from the same template the Windows preview uses.
        ProfileTemplate.materializeConfig(template, config, key)
        WorkspaceSnapshots.ensureAgents(workspace)
        val settingsGateway = object : SettingsGateway { override fun load() = settings }
        val engine = openHarness()
        val chat = ChatController(
            settingsGateway,
            engine,
            capabilities = capabilities(),
            nativeWorkspaces = true, speech = speech, say = {}, emitter = events, scope = scope,
        )
        conversation = Conversation(settingsGateway, history, cards, com.mindtravel.reduction.plugin.skill.PromptPack, chat, events, { java.time.LocalDate.now().toString() })
        conversation.onWorkspaceDeliveryReady = { if (!closed.get()) taskHarness.wake() }
        conversation.onWorkspaceDelivery = { _, text -> deliveries.add(Delivery(System.nanoTime(), text)); answered.incrementAndGet() }
        taskHarness.refresh()
    }

    /**
     * The chat engine the product would use for the selected harness. Beta is built the way the
     * desktop builds it: the plugin named on the classpath receives the same host services, creates
     * the task harness and supplies its own conversation engine; the benchmark never hand-assembles
     * a second beta chain that could drift from production.
     */
    private fun openHarness(): ChatEngine {
        if (beta) {
            val services = DesktopHarnessServices(
                data, config, { settings }, lock, store, cards, desktopPublicPrivacy(), gateway,
                CardSources(File(config, "mounts.json")), log, { conversation }, { history },
                peer, { message -> errors.add(message) }, DesktopRuntime.company,
                integrationConfig, toolPlugins, {},
            )
            val context = PluginContext(CancelSignal(), mapOf(DesktopHarnessServices::class.java to services))
            val plugin = PluginHost.shared().create(PluginKind.HARNESS, harnessId, context) as DesktopHarnessPlugin
            taskHarness = plugin.create(context)
            return requireNotNull(taskHarness.conversation()) { "The $harnessId harness supplied no conversation engine" }
        }
        val superAgent = DesktopSuperAgent(data, config, { settings }, lock, store, cards, desktopPublicPrivacy(), gateway,
            CardSources(File(config, "mounts.json")), log, { conversation }, { history },
            peer, { message -> errors.add(message) }, platform = DesktopRuntime.company,
            researchSettings = superAgentTools.researchSettings,
            registerNativeTools = superAgentTools::registerNativeTools)
        owner = superAgent
        taskHarness = desktopSuperAgentHarness(
            File(data, "native-runtime/assistant-questions.sqlite3"),
            activePhone = { null },
            receiveAnswer = { message, note, deliveryId, session ->
                conversation.submit(message, note, emptyList(), trace = session, deliveryId = deliveryId, privateRouting = true)
            },
        ) { superAgent }
        return ChatSession(gateway)
    }

    /**
     * Beta owns the conversation: assistant workspace tools and pending questions belong to the old
     * chain, so only the origin hand-off runs and the registry stays empty. The old harness keeps its
     * assistant tools unchanged.
     */
    private fun capabilities(): (AppSettings, String, String, DispatchOrigin, CancelSignal) -> AssistantTurnCapabilities {
        if (beta) return { _, turn, _, origin, _ ->
            taskHarness.bindAssistant(origin, turn, AssistantWorkspaceAccess(false, false, emptyList()),
                SuperAgentConversationDelivery.DESKTOP)
            AssistantTurnCapabilities()
        }
        return { current, turn, _, origin, _ ->
            val old = requireNotNull(owner) { "the old harness is not assembled" }
            taskHarness.bindAssistant(origin, turn, old.assistantAccess(current), SuperAgentConversationDelivery.DESKTOP).let {
                AssistantTurnCapabilities(workspaceTools = it.tools, completeWorkspaceReply = it.completeReply,
                    cardsThroughWorkspace = true)
            }
        }
    }

    /**
     * What this case's user would say when the product asks them something. The reply comes from
     * the same model as the roles, given only who the user is and what was asked, so it costs one
     * call and is counted with this run. Null when the model gave no usable answer.
     */
    fun askSimulatedUser(persona: String, request: String, question: String): String? {
        val answer = askModel(
            "你在扮演一位真实用户。下面是你的情况：\n$persona\n\n" +
                "你之前对助手说过一句话，现在它反过来问你。用这位用户的口吻直接回答它的问题，一两句话，" +
                "只说用户会说的内容，不要解释你在扮演谁，不要反问。",
            "我之前说的是：$request\n\n它问我：$question",
            temperature = 0.2,
        )
        return answer?.take(500)
    }

    /** The one end-of-run model call that judges the dialogue and the card. */
    fun askJudge(system: String, user: String): String? = askModel(system, user, temperature = 0.0)

    private fun askModel(system: String, user: String, temperature: Double): String? {
        val text = StringBuilder()
        val failure = runCatching {
            gateway.stream(ChatRequest(key, simulatedUserModel, listOf(
                ChatMessage(Role.SYSTEM, system),
                ChatMessage(Role.USER, user)
            ), emptyList(), temperature = temperature, modelPlugin = "deepseek", apiBase = simulatedUserBase)) { event ->
                if (event is ChatStreamEvent.Content) text.append(event.text)
            }
        }.exceptionOrNull()
        if (failure != null) errors.add("simulated model: $failure")
        return text.toString().trim().takeIf { it.isNotEmpty() }
    }

    /** The user's own message, sent through the same Conversation the desktop page submits to. */
    fun submitText(text: String): Boolean = conversation.submit(text)

    /** A file the user attaches with no words of their own, as the chat composer sends it. */
    fun submitAttachment(request: String, name: String, mime: String, text: String): Boolean =
        conversation.submitWithPictures(request, JSONArray().put(JSONObject().put("name", name).put("mediaType", mime).put("text", text)).toString())

    /** A result or acknowledgement as it reached the user's conversation, with when it arrived. */
    internal data class Delivery(val atNs: Long, val text: String)

    fun deliveriesSoFar(): List<Delivery> = deliveries.toList()

    fun deliveriesSince(nanos: Long): List<Delivery> = deliveries.filter { it.atNs >= nanos }

    fun errorsSeen(): List<String> = errors.toList()

    /** Everything the assistant has been told back into the conversation, read from the saved history. */
    fun savedDeliveries(): List<HistoryRepository.Entry> {
        var saved: HistoryRepository.Snapshot? = null
        HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent-context")) { log }.load { saved = it }
        return saved!!.entries.filter { it.id.startsWith("workspace-result-") || it.id.startsWith("chief-result-") }
    }

    /** Cards are a legitimate deliverable: a personal-workspace run reports through the card library. */
    fun savedCards(): List<com.mindtravel.reduction.runtime.api.materials.Card> = store.cards()

    fun savedConversation(): List<HistoryRepository.Entry> {
        var saved: HistoryRepository.Snapshot? = null
        HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent-context")) { log }.load { saved = it }
        return saved!!.entries
    }

    /**
     * The projects whose tickets this run reads. Beta keeps one hidden internal workspace, which the
     * product hides from the folder list but still reads by id; the old harness lists its folders.
     */
    fun projects(): List<String> = if (beta) listOf(DesktopBetaWorkspace.ID) else taskHarness.workspaces()
        .getJSONArray("workspaces").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).getString("project") } }

    fun read(project: String): JSONObject = taskHarness.read(project)

    fun refresh() = taskHarness.refresh()

    fun wake() { if (!closed.get()) taskHarness.wake() }

    fun pause(millis: Long) { Thread.sleep(millis) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { taskHarness.close() }
        scope.cancel()
        runCatching { log.close() }
    }

    companion object {
        const val OLD_HARNESS = "superagent"
        const val BETA_HARNESS = "superagent-beta"

        /** A Gradle property selects a harness; absent, the benchmark follows the shipped default. */
        fun selectedHarness(): String {
            val id = System.getProperty("deliveryBenchmarkHarness").orEmpty().trim().ifBlank { DesktopDefaults.taskHarness }
            require(id == OLD_HARNESS || id == BETA_HARNESS) {
                "Unknown harness '$id'; expected $OLD_HARNESS or $BETA_HARNESS"
            }
            return id
        }

        fun millis(since: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)
    }
}

/**
 * No device and no synthesis: an utterance ends when it is closed, exactly as with speech turned
 * off. Every push is kept in order so a turn can be checked against what it said before its reply.
 */
internal class RecordingSpeech : SpeechController {
    private val endings = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    private val pushes = CopyOnWriteArrayList<String>()

    fun mark(): Int = pushes.size

    fun since(mark: Int): List<String> = pushes.drop(mark)

    override fun open(id: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, onEnd: () -> Unit) { endings[id] = onEnd }
    override fun push(id: String, text: String) { pushes.add(text) }
    override fun restart(id: String) = Unit
    override fun close(id: String) { endings.remove(id)?.invoke() }
    override fun stop(notify: Boolean) { endings.clear() }
}
