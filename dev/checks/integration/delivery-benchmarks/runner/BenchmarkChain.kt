package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.app.desktophost.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.host.DesktopSuperAgent
import com.mindtravel.reduction.app.desktophost.host.DesktopTaskHarness
import com.mindtravel.reduction.app.desktophost.host.SuperAgentTools
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.app.desktophost.host.desktopSuperAgentHarness
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.desktop.SuperAgentConversationDelivery
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.http.DeepSeekHttp
import com.mindtravel.reduction.runtime.loading.tool.ToolEndpoint
import com.mindtravel.reduction.runtime.model.DiagnosticChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The desktop SuperAgent chain exactly as the host assembles it: one Conversation as the chat entry,
 * the DesktopSuperAgent workspace host behind it, and the real DeepSeek transport underneath.
 * Only the platform-specific UI, audio and phone pairing are left out.
 */
internal class BenchmarkChain(
    root: File,
    private val projectId: String,
    private val model: String,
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
    private val gateway = DiagnosticChatGateway(CompletionsGateway(DeepSeekHttp().withoutRedirects()))
    private val errors = CopyOnWriteArrayList<String>()
    private val deliveries = CopyOnWriteArrayList<Delivery>()
    private val closed = AtomicBoolean()
    val modelRequests = AtomicInteger()
    private val answered = AtomicInteger()

    private fun profile() = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(DeepSeekHttp.DEFAULT_BASE_URL, model, key)))

    @Volatile
    var settings = AppSettings(
        autoSpeak = false,
        agentDirectories = listOf(AgentDirectory(workspace.path, writable = true, projectId = projectId)),
        roleModels = RoleModels(profile(), profile(), profile()),
    )
    /**
     * The benchmark profile is throwaway, so the credential is sealed with a local identity rather
     * than the desktop's per-machine key. It never leaves the isolated profile or reaches an artefact.
     */
    private val integrationConfig = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
    private val toolPlugins = ToolPlugins(config) {
        val connection = integrationConfig.localApi("mika")
        ToolEndpoint(connection.endpoint, connection.credential)
    }
    private val superAgentTools by lazy { SuperAgentTools(integrationConfig, toolPlugins) { settings } }

    lateinit var conversation: Conversation
    lateinit var owner: DesktopSuperAgent
    lateinit var taskHarness: DesktopTaskHarness

    private val events = object : EventSink {
        override fun emit(event: NativeEvent) = Unit
        override fun onError(id: String, message: String) { errors.add(message) }
    }

    init {
        // Same credential the desktop accepts when the user fills in the web-search service.
        integrationConfig.localApiSettings(JSONObject()
            .put("id", "search")
            .put("action", "save")
            .put("revision", 0)
            .put("endpoint", DeepSeekHttp.DEFAULT_BASE_URL)
            .put("credentialAction", "replace")
            .put("credential", key))
        File(workspace, "AGENTS.md").writeText(
            "Work inside this workspace. Read what you need, run the tools you need, and leave the requested deliverable here.")
        openOwner()
        val settingsGateway = object : SettingsGateway { override fun load() = settings }
        val cache = TtsCache(File(data, "tts"))
        val audio = object : AudioGateway {
            override fun transcribe(apiKey: String, wav: ByteArray): String = error("No ASR in the benchmark host")
            override fun synthesize(apiKey: String, text: String, voice: String): ByteArray = error("Speech is off in the benchmark host")
        }
        val output = object : SpeechOutput {
            override fun start(onStart: () -> Unit, onDone: () -> Unit): Long = 0
            override suspend fun send(pcm: ByteArray, token: Long): Boolean = false
            override fun finish(token: Long) = Unit
            override fun stop() = Unit
        }
        val speech = SpeechController(settingsGateway, ReplyStreamer(TtsSynthesizer(audio, cache), output, scope), cache, events)
        val chat = ChatController(
            settingsGateway,
            ChatSession(gateway),
            capabilities = { current, turn, _, origin, _ ->
                taskHarness.bindAssistant(origin, turn, owner.assistantAccess(current), SuperAgentConversationDelivery.DESKTOP).let {
                    AssistantTurnCapabilities(workspaceTools = it.tools, completeWorkspaceReply = it.completeReply,
                        cardsThroughWorkspace = true)
                }
            },
            nativeWorkspaces = true, speech = speech, say = {}, emitter = events, scope = scope,
        )
        conversation = Conversation(settingsGateway, history, cards, chat, events, { java.time.LocalDate.now().toString() })
        conversation.onWorkspaceDeliveryReady = { if (!closed.get()) owner.wake() }
        conversation.onWorkspaceDelivery = { _, text -> deliveries.add(Delivery(System.nanoTime(), text)); answered.incrementAndGet() }
        owner.refresh()
    }

    private fun openOwner() {
        owner = DesktopSuperAgent(data, config, { settings }, lock, store, cards, desktopPublicPrivacy(), gateway,
            CardSources(File(config, "mounts.json")), log, { conversation }, { history },
            object : DesktopPeerAuthority {
                override fun current(): String? = null
                override fun <T> withCurrent(action: (String?) -> T): T = action(null)
            }, { message -> errors.add(message) }, platform = DesktopRuntime.company,
            researchSettings = superAgentTools.researchSettings,
            registerNativeTools = superAgentTools::registerNativeTools)
        taskHarness = desktopSuperAgentHarness(
            File(data, "native-runtime/assistant-questions.sqlite3"),
            projects = { settings.agentDirectories.map { it.projectId } },
            activePhone = { null },
            receiveAnswer = { message, note, deliveryId, session ->
                conversation.submit(message, note, emptyList(), trace = session, deliveryId = deliveryId, privateRouting = true)
            },
        ) { owner }
    }

    /** The user's own message, sent through the same Conversation the desktop page submits to. */
    fun submitText(text: String): Boolean = conversation.submit(text)

    /** A file the user attaches with no words of their own, as the chat composer sends it. */
    fun submitAttachment(name: String, mime: String, text: String): Boolean =
        conversation.submitWithPictures("", JSONArray().put(JSONObject().put("name", name).put("mediaType", mime).put("text", text)).toString())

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

    fun projects(): List<String> = owner.workspaces().getJSONArray("workspaces").let { rows ->
        (0 until rows.length()).map { rows.getJSONObject(it).getString("project") }
    }

    fun read(project: String): JSONObject = owner.read(project)

    fun wake() { if (!closed.get()) owner.wake() }

    fun pause(millis: Long) { Thread.sleep(millis) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { owner.close() }
        scope.cancel()
        runCatching { log.close() }
    }

    companion object {
        fun millis(since: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)
    }
}
