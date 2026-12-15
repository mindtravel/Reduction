package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.ConversationAssembly
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktopcommon.host.TaskHarness
import com.mindtravel.reduction.app.desktopcommon.host.ProfileTemplate
import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.audio.TestSpeechController
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.tool.TestCompanyToolPlugins
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.DiagnosticChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The desktop conversation and harness chain exactly as the host assembles it, with the real
 * DeepSeek transport underneath. Only the platform-specific UI, audio and phone pairing are left out.
 */
internal class BenchmarkChain(
    root: File,
    private val projectId: String,
    private val template: File,
    private val key: String,
    directories: List<AgentDirectory>? = null,
    configDirectory: File = File(root, "config"),
) : AutoCloseable {
    val data = File(root, "data").apply { mkdirs() }
    val config = configDirectory.apply { mkdirs() }
    val workspace = File(root, "workspace").apply { mkdirs() }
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

    /**
     * The benchmark profile is throwaway, so the credential is sealed with a local identity rather
     * than the desktop's per-machine key. It never leaves the isolated profile or reaches an artefact.
     */
    private val integrationConfig = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
    private val toolPlugins = TestCompanyToolPlugins(CapabilityPackages(config))
    private val settingsGateway: TestSettingsGateway = TestSettingsGateway(
        ProfileTemplate.settings(template, key).copy(
            agentDirectories = directories ?: listOf(AgentDirectory(workspace.path, access = WorkspacePermission.WRITE, projectId = projectId)),
        ),
    )
    var settings: AppSettings
        get() = this.settingsGateway.settings
        set(value) { this.settingsGateway.settings = value }

    private val simulatedUser = checkNotNull(com.mindtravel.reduction.runtime.api.settings.ModelPlugins.provider("deepseek"))
    private val simulatedUserModel get() = simulatedUser.defaultModel
    private val simulatedUserBase get() = simulatedUser.defaultBaseUrl

    /** Which task harness this run assembles; blank in Gradle follows the shipped desktop default. */
    val harnessId = selectedHarness()

    private val events = TestEventSink(onEvent = { event ->
        if (event is NativeEvent.Error) errors.add(event.message)
    })

    private val peer = TestDesktopPeerAuthority()

    private val assembly = ConversationAssembly(
        harnessId = harnessId,
        data = data,
        settings = settingsGateway,
        history = history,
        cards = cards,
        prompts = PromptPack,
        gateway = gateway,
        emitter = events,
        speech = speech,
        say = {},
        scope = scope,
        today = { java.time.LocalDate.now().toString() },
        services = { conversation, history ->
            DesktopHarnessServices(
                data, config, { settings }, lock, store, cards, desktopPublicPrivacy(), gateway,
                CardSources(File(config, "mounts.json")), log, conversation, history,
                peer, { message -> errors.add(message) }, DesktopRuntime.company,
                integrationConfig, toolPlugins, {},
            )
        },
        cardsThroughWorkspace = true,
    )

    lateinit var conversation: Conversation
    lateinit var taskHarness: TaskHarness

    init {
        // The benchmark profile starts from the same template the Windows preview uses.
        ProfileTemplate.materializeConfig(template, config, key)
        WorkspaceSnapshots.ensureAgents(workspace)
        taskHarness = assembly.open()
        conversation = assembly.conversation
        conversation.onWorkspaceDeliveryReady = { if (!closed.get()) taskHarness.wake() }
        conversation.onWorkspaceDelivery = { _, text -> deliveries.add(Delivery(System.nanoTime(), text)); answered.incrementAndGet() }
        taskHarness.refresh()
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

    /** Read the card library again through a fresh store, as a reopen would. */
    fun persistedCards(): List<com.mindtravel.reduction.runtime.api.materials.Card> =
        PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))).cards()

    fun savedConversation(): List<HistoryRepository.Entry> {
        var saved: HistoryRepository.Snapshot? = null
        HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent-context")) { log }.load { saved = it }
        return saved!!.entries
    }

    /**
     * The projects whose tickets this run reads. Beta keeps one hidden internal workspace, which the
     * product hides from the folder list but still reads by id; the old harness lists its folders.
     */
    fun projects(): List<String> = listOf(DesktopBetaWorkspace.ID)

    fun read(project: String): JSONObject = taskHarness.read(project)

    /** One workspace resource, such as a ticket's triggers, through the same read the host exposes. */
    fun read(project: String, query: String): JSONObject = taskHarness.read(project, query)

    fun refresh() = taskHarness.refresh()

    fun wake() { if (!closed.get()) taskHarness.wake() }

    fun pause(millis: Long) { Thread.sleep(millis) }

    private val stateDirectory: File get() = File(data, "native-runtime/superagent-beta")
    private val ticketsDatabase: File get() = File(stateDirectory, "orchestrator.sqlite")
    private val sessionsDatabase: File get() = File(stateDirectory, "sessions.sqlite")

    private fun <T> readDatabase(file: File, action: (java.sql.Connection) -> T): T? {
        if (!file.isFile) return null
        return runCatching {
            DriverManager.getConnection("jdbc:sqlite:" + file.toURI().toASCIIString() + "?mode=ro").use { connection ->
                connection.autoCommit = false
                try { action(connection).also { connection.commit() } } catch (failure: Throwable) {
                    runCatching { connection.rollback() }
                    throw failure
                }
            }
        }.getOrNull()
    }

    /** Raw committed ticket records, the same JSON the engine stores. */
    fun ticketRecords(): List<JSONObject> = readDatabase(ticketsDatabase) { connection ->
        connection.prepareStatement("SELECT value FROM ticket ORDER BY rowid").use { statement ->
            statement.executeQuery().use { rows ->
                val result = mutableListOf<JSONObject>()
                while (rows.next()) result += JSONObject(rows.getString(1))
                result
            }
        }
    } ?: emptyList()

    fun storedValue(key: String): Any? = readDatabase(ticketsDatabase) { connection ->
        connection.prepareStatement("SELECT value FROM kv WHERE key=?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else org.json.JSONTokener(rows.getString(1)).nextValue()
            }
        }
    }

    fun storedValues(prefix: String): List<JSONObject> = readDatabase(ticketsDatabase) { connection ->
        connection.prepareStatement("SELECT key,value FROM kv WHERE key LIKE ? ESCAPE '\\' ORDER BY key").use { statement ->
            statement.setString(1, prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
            statement.executeQuery().use { rows ->
                val result = mutableListOf<JSONObject>()
                while (rows.next()) {
                    val parsed = runCatching { org.json.JSONTokener(rows.getString(2)).nextValue() }.getOrNull()
                    result += JSONObject().put("key", rows.getString(1)).put("value", parsed)
                }
                result
            }
        }
    } ?: emptyList()

    fun ticketDeliverables(ticketId: String): List<String> =
        (storedValue("ticket-deliverables:$ticketId") as? JSONArray)?.let { array ->
            (0 until array.length()).mapNotNull { array.opt(it) as? String }
        }.orEmpty()

    /** Durable native tool receipts with the receipt identity and result. */
    fun toolReceipts(): List<JSONObject> = storedValues("native-tool-receipt:").mapNotNull { it.optJSONObject("value") }

    /** Messages committed to one worker session, in history order. */
    fun workerHistory(ticketId: String): List<JSONObject> = readDatabase(sessionsDatabase) { connection ->
        connection.prepareStatement("SELECT box,value FROM session_message WHERE session=? ORDER BY seq").use { statement ->
            statement.setString(1, "worker-$ticketId")
            statement.executeQuery().use { rows ->
                val result = mutableListOf<JSONObject>()
                while (rows.next()) {
                    val encoded = JSONObject(rows.getString(2))
                    result += JSONObject().put("box", rows.getString(1))
                        .put("id", encoded.optString("id"))
                        .put("message", encoded.optJSONObject("message") ?: JSONObject())
                }
                result
            }
        }
    } ?: emptyList()

    fun taskCounts(): JSONObject = runCatching { taskHarness.taskCounts(DesktopBetaWorkspace.ID) }.getOrDefault(JSONObject())

    fun masterRunning(): Boolean = runCatching {
        taskHarness.read(DesktopBetaWorkspace.ID).optJSONObject("master")?.optBoolean("running") == true
    }.getOrDefault(false)

    fun workspacePath(name: String): File? = settings.agentDirectories.firstOrNull { it.projectId == name }?.let { File(it.path) }

    fun setWorkspaceAccess(name: String, access: WorkspacePermission) {
        val current = settings.agentDirectories
        val found = current.any { it.projectId == name }
        require(found) { "工作区不存在：$name" }
        val updated = current.map { if (it.projectId == name) it.copy(access = access) else it }
        settings = settings.copy(agentDirectories = updated)
        taskHarness.refresh()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { taskHarness.close() }
        scope.cancel()
        runCatching { log.close() }
    }

    companion object {
        const val BETA_HARNESS = "superagent-beta"

        /** A Gradle property may name the harness; the old value maps to the one beta harness. */
        fun selectedHarness(): String {
            val id = System.getProperty("deliveryBenchmarkHarness").orEmpty().trim().ifBlank { DesktopDefaults.taskHarness }
            require(id == "superagent" || id == BETA_HARNESS) {
                "Unknown harness '$id'; expected $BETA_HARNESS"
            }
            return BETA_HARNESS
        }

        fun millis(since: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)
    }
}

/**
 * No device and no synthesis: an utterance ends when it is closed, exactly as with speech turned
 * off. Every push is kept in order so a turn can be checked against what it said before its reply.
 */
internal class RecordingSpeech : TestSpeechController() {
    fun mark(): Int = pushes.size

    fun since(mark: Int): List<String> = pushes.drop(mark).map { it.second }
}
