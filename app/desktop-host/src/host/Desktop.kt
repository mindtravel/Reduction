package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.pluginHost

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.ConversationAssembly
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktopcommon.host.DesktopStartupTiming
import com.mindtravel.reduction.app.desktopcommon.host.TaskHarness
import com.mindtravel.reduction.app.desktopcommon.host.WorkspaceStartup
import com.mindtravel.reduction.app.desktopcommon.host.installedModelPlugins

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureCoordinator
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureOwner
import com.mindtravel.reduction.plugin.device.desktopcapture.CapturePurpose
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureSubmission
import com.mindtravel.reduction.app.desktophost.capture.PageSpeech
import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotations
import com.mindtravel.reduction.plugin.device.desktopcapture.SystemAudio
import com.mindtravel.reduction.app.desktophost.capture.desktopRealtimeVoice
import com.mindtravel.reduction.app.desktophost.capture.DoubaoStreamingCapture
import com.mindtravel.reduction.plugin.standard.voice.DoubaoSpeech
import com.mindtravel.reduction.plugin.standard.voice.model.DoubaoRealtime
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.http.DesktopBridge
import com.mindtravel.reduction.app.desktophost.http.DesktopHttpResources
import com.mindtravel.reduction.app.desktophost.http.DesktopHttpRoutes
import com.mindtravel.reduction.app.desktophost.http.PageLink
import com.mindtravel.reduction.app.desktophost.main
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint
import com.mindtravel.reduction.app.desktophost.pairing.RelayTunnel

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults


import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy


import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles





import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.plugin.standard.cards.history.CardVersionStore

import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.api.workflow.TaskHarnessOwner
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.tool.support.LocalApiConnection
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.cards.export.ArticleBuilder
import com.mindtravel.reduction.plugin.standard.tasks.MemoCard
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.plugin.standard.tasks.tools.MemoTool
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.app.desktophost.host.activity.AgentActivity
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.plugin.standard.voice.EndWords
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.plugin.standard.voice.SpokenCues
import com.mindtravel.reduction.data.files.media.WavPcm
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.Executors
import com.mindtravel.reduction.logging.audit.VoiceTrace
import com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.model.CardModelSessionFactory
import com.mindtravel.reduction.plugin.standard.cards.model.CardModelJobs
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.process.ChildProcesses
import java.util.concurrent.Semaphore

/** The desktop has one workspace harness; the identifier stays stable for stored references. */
internal val WORKSPACE_HARNESS = DesktopDefaults.taskHarness

/** Both recognizers enter here once, after commit. Only dictation may call the writing model. */
internal fun deliverPetTranscript(purpose: CapturePurpose, text: String, write: () -> String,
                                  show: (String,String) -> Unit) {
    if (purpose != CapturePurpose.Dictation) return show(text,"transcript")
    show("整理中…","dictation-progress")
    val written = runCatching(write).getOrNull()?.takeIf { it.isNotBlank() }
    show(written ?: text,"dictation")
}

class Desktop(
    private val data: File,
    val configDir: File,
    private val port: Int = DesktopDefaults.port,
    private val dataLock: DataDirectoryLock = DataDirectoryLock.acquire(data),
) {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val exitGate = Any()
    @Volatile private var exitStarted = false
    @Volatile private var exitHandler: (() -> Unit)? = null
    @Volatile private var pageExitWork: List<String> = emptyList()
    @Volatile internal var startupNotice: String? = null
    private val company = DesktopRuntime.company
    private val workspaceStartup = WorkspaceStartup(::recoverWorkspaces) { Logs.add("工作区启动恢复失败：" + it.javaClass.simpleName) }
    private val personalWorkspace = DesktopBetaWorkspace(data)
    private fun assistantAccess(snapshot: AppSettings, scope: (String) -> String) =
        AssistantWorkspaceAccess.resolve(personalWorkspace.effectiveSettings(snapshot), scope)
    private var maintenanceThread: Thread? = null
    internal fun serverReady() {
        workspaceStartup.serverReady()
        relayTunnel?.start()
        if (maintenanceThread == null) {
            maintenanceThread = Thread({
                // Let the first screen settle; this is a startup delay, not a state poll.
                runCatching { Thread.sleep(10_000L) }
                runCatching { DesktopStartupTiming.measure("dataMaintenance") { dataMaintenance.cleanup() } }
                    .onFailure { Logs.add("数据清理失败：" + (it.message ?: it.javaClass.simpleName)) }
            }, "reduction-data-maintenance").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }
    }

    internal fun setExitHandler(handler: () -> Unit) { exitHandler = handler }

    /** Retires a relay supervisor left by a previous Windows installation. */
    internal fun retireLegacyRelaySupervisor() {
        val result = runCatching { LegacyRelaySupervisor.retire(DesktopRuntime.platform.paths.root) }.getOrNull() ?: return
        Logs.add(result.message)
        if (result.outcome == "unrecognized") {
            startupNotice = result.message
            System.err.println(result.message)
        }
    }

    /** The page reports its local drafts and unresolved card writes; the backend owns the single answer. */
    internal fun updatePageExitWork(raw: JSONObject): JSONObject {
        val items = raw.optJSONArray("items") ?: return JSONObject().put("error", "items must be an array")
        val normalized = ArrayList<String>()
        for (index in 0 until items.length()) {
            val item = items.optString(index, "").trim()
            if (item.isNotEmpty() && item.length <= 120) normalized += item
            if (normalized.size >= 32) break
        }
        pageExitWork = normalized.distinct()
        return JSONObject().put("ok", true)
    }

    internal fun pendingExitWork(): List<String> {
        val items = ArrayList<String>()
        if (conversation.isBusy()) items += "正在处理对话"
        val holders = captures.holders()
        if (holders.length() > 0) items += if (holders.length() == 1) "正在录音" else "${holders.length()} 个录音正在进行"
        val confirmations = toolPlugins.pendingConfirmations().length()
        if (confirmations > 0) items += "$confirmations 项操作待确认"
        val drafts = cardFiles.pendingDrafts()
        if (drafts.isNotEmpty()) items += "${drafts.size} 张卡片有未保存的草稿"
        workspacesOwner.currentOrNull()?.let { harness ->
            val work = harness.pendingWork()
            for (index in 0 until work.length()) {
                val label = work.optJSONObject(index)?.optString("label", "").orEmpty().trim()
                if (label.isNotEmpty()) items += label
            }
        }
        items += pageExitWork
        return items.map(String::trim).filter(String::isNotEmpty).distinct()
    }

    /**
     * The one exit decision shared by the tray, pet menu, settings page and launcher stop.
     * Pending work asks once; without work, or after confirmation, the registered exit handler
     * runs the same shutdown path as the JVM shutdown hook.
     */
    internal fun exitRequest(confirm: Boolean): JSONObject = synchronized(exitGate) {
        if (exitStarted) return JSONObject().put("status", "exiting")
        val items = pendingExitWork()
        if (items.isNotEmpty() && !confirm) {
            return JSONObject().put("status", "confirm").put("count", items.size)
                .put("items", org.json.JSONArray(items))
        }
        exitStarted = true
        val handler = exitHandler
        Thread({
            try {
                if (handler != null) handler() else closeWorkspaces()
            } catch (failure: Throwable) {
                System.err.println("退出失败：${failure.message ?: failure.javaClass.simpleName}")
                Logs.add("退出失败：${failure.message ?: failure.javaClass.simpleName}")
            }
        }, "reduction-exit-request").apply { isDaemon = false; start() }
        JSONObject().put("status", "exiting")
    }
    private fun recoverWorkspaces() = DesktopStartupTiming.measure("startWorkspaceNotifications") {
        val harness = workspaces
        harness.deliverQueuedAnswers()
        DesktopStartupTiming.measure("wake") { harness.wake() }
        page.onAgentActivity(activity(5))
    }
    init {
        com.mindtravel.reduction.runtime.permissions.WorkflowPolicy.useConfig(configDir)
        com.mindtravel.reduction.plugin.skill.PromptSources.configure(configDir)
        File(configDir, "account-device").deleteRecursively()
    }
    private val main = Executors.newSingleThreadExecutor { Thread(it, "reduction-main").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher())

    private val page: PageLink = PageLink(playingId = { speech.playingId })
    /** The page says when its Settings form is saving or resolving a conflict. */
    private val settingsGuideBlocked = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Set by the one open path below; cleanup reads only this flag. */
    private val libraryHealth = LibraryHealth()
    private val dataMaintenance = DataDirectoryMaintenance(data,
        activePaths = {
            listOf("library-core", "directory-lock", "chat-context", "personal-log", "library-snapshots", "library-recovery")
                .flatMap { DataDirectoryManifest.entry(it).paths }
                .map { File(data, it.trimEnd('/')).toPath().toAbsolutePath().normalize() }.toSet()
        },
        activeTraceIds = { diagnosticLog.activeTraceIds() },
        libraryOpened = { libraryHealth.isOpen },
        lease = dataLock,
        // The host has no trace-to-task map, so any unfinished work means "cannot say": no trace
        // is cleaned while it runs.
        unfinishedTraceIds = {
            val busy = conversation.isBusy() ||
                (workspacesOwner.currentOrNull()?.pendingWork()?.length() ?: 0) > 0 ||
                captures.holders().length() > 0
            if (busy) null else emptySet()
        })
    private val diagnosticLog = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.configure(File(data, "diagnostics"),
        build = javaClass.getResourceAsStream("/reduction-source-version.txt")?.bufferedReader()?.use { it.readText().trim() } ?: "unknown",
        recoveryExecutor = java.util.concurrent.Executor { task ->
            Thread({ DesktopStartupTiming.measure("diagnosticHistory") { task.run() } },"desktop-diagnostic-history").apply {
                isDaemon=true; priority=Thread.MIN_PRIORITY; start()
            }
        }, warning = { warning -> page.onError("diagnostic-storage", warning.optString("message", "诊断日志空间不足或保存失败，请迁移日志目录；已有记录不会自动删除。")) })
    private val assistantAuthorization = "Bearer " + java.util.UUID.randomUUID().toString()
    init {
        com.mindtravel.reduction.plugin.tool.support.writePrivateText(
            File(configDir,"assistant-$port.header").toPath(),"Authorization: $assistantAuthorization\n")
        java.nio.file.Files.deleteIfExists(File(configDir, "secretary-$port.header").toPath())
    }
    private val apiCredentialCipher by lazy { DesktopSettingsKey.locked(configDir.toPath(), DesktopSettingsKey::read) }
    private val integrationConfig = IntegrationConfig(File(configDir,"integrations.json"), { apiCredentialCipher.seal(it) }, { apiCredentialCipher.open(it) })
    private val toolPlugins = ToolPlugins(configDir, DesktopMcp.windows(data, { company.workspaceSandbox() },
        approval = { request, answer -> askConfirmation(request, answer) },
        approvalResolved = { id, outcome -> page.approvalResolved(id, outcome) },
        confirmationsChanged = { page.onTasksChanged() }),
        com.mindtravel.reduction.app.desktopcommon.host.DesktopSearch(integrationConfig) { settings.load() }) {
        val connection=integrationConfig.localApi("mika")
        com.mindtravel.reduction.runtime.loading.tool.ToolEndpoint(connection.endpoint, connection.credential)
    }
    private val personalStore = data.let { directory ->
        com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary(directory) { JdbcLedger(File(directory, com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE)) }
    }.also { libraryHealth.confirmOpened(data) }
    private val librarySettings = com.mindtravel.reduction.plugin.standard.settings.LibrarySettings(personalStore)
    private val settings = DesktopSettings(configDir, librarySettings)
    private val settingsEditLock = Any()
    init { toolPlugins.bindLibrary(librarySettings) }
    private val cards = CardRepository(personalStore, File(data, ".cards-render"))
    private val cardVersions = CardVersionStore(data,personalStore)
    init { com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards.bind(cards, com.mindtravel.reduction.plugin.skill.PromptSources) }
    /** The author's private log on this machine: exchanges, audio and app actions, by exchange id. */
    private val personalLog = PersonalLog(File(data, "personal-log"))
    /** To-dos, kept as the phone keeps them; a computer has no alarms, so the review card is the reminder. */
    private val memos = MemoStore(personalStore)
    private fun audioCredential(connection: LocalApiConnection) =
        if (connection.revision == 0L) settings.loadForEdit().apiKey else connection.credential

    // Status only needs to know whether a handle exists. Resolve the actual handle afresh at use.
    private fun asrReady() = integrationConfig.voiceService().usesDoubao ||
        audioCredential(integrationConfig.localApi("asr")).isNotBlank()

    private fun audioBinding(id: String): com.mindtravel.reduction.runtime.config.AudioServiceBinding? {
        require(id == "asr" || id == "tts")
        val connection = integrationConfig.localApi(id)
        val legacy = connection.revision == 0L
        val key = audioCredential(connection)
        if (key.isBlank()) return null
        val epoch = if (legacy) audioDigest(key) else connection.revision.toString()
        val handle = personalStore.libraryId.value + "/" + id + "/" + epoch
        return com.mindtravel.reduction.runtime.config.AudioServiceBinding(handle,connection.endpoint,key,legacy)
    }
    private fun audioDigest(value: String) = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

    private val voiceSettings = object : com.mindtravel.reduction.runtime.config.SettingsGateway {
        override fun load()=settings.load()
        override fun audioHandle(service: String): String {
            val voice = integrationConfig.voiceService()
            if (!voice.usesDoubao) return audioBinding(service)?.handle.orEmpty()
            val epoch = audioDigest(voice.doubaoCredential + "\u0000" + voice.doubaoVoice)
            return personalStore.libraryId.value + "/doubao/" + epoch
        }
        override fun previewAudioHandle(legacyDraft:String)=audioHandle("tts")
    }
    private val modelHttp = ModelHttp(
        baseUrl = com.mindtravel.reduction.runtime.api.settings.ModelPlugins.defaultBase("deepseek"),
        log = com.mindtravel.reduction.logging.diagnostics.Logs::add)
    private val modelPlugins get() = installedModelPlugins
    // The page sends the draft entry; the answer names the adapter and never repeats the key.
    private fun detectModelEndpoint(raw: String): String {
        val draft = org.json.JSONObject(raw)
        val headers = draft.optJSONObject("headers")?.let { map -> map.keys().asSequence().associateWith(map::getString) }.orEmpty()
        val found = com.mindtravel.reduction.runtime.model.EndpointDetector(modelPlugins).detect(
            com.mindtravel.reduction.runtime.model.EndpointTarget(draft.getString("baseUrl").trim().trimEnd('/'),
                draft.optString("key"), draft.getString("model"), headers, draft.optString("sessionHeader")))
        return org.json.JSONObject().put("ok", found.endpoint != null).put("protocol", found.endpoint?.protocol.orEmpty())
            .put("label", found.label).put("message", found.message).toString()
    }
    // The page names each role's saved choice and never sends a key; the host reads the saved key itself
    // and answers with balances or plans only. Reads are kept briefly and only made when the page asks.
    private fun modelAccounts(raw: String): String {
        val request = org.json.JSONObject(raw)
        val refresh = request.optBoolean("refresh")
        val saved = settings.load().roleModels
        val answer = org.json.JSONObject()
        val roles = request.optJSONArray("roles") ?: org.json.JSONArray()
        for (index in 0 until roles.length()) {
            val row = roles.optJSONObject(index) ?: continue
            val role = row.optString("role")
            val profile = when (role) { "assistant" -> saved.assistant; "worker" -> saved.worker; else -> continue }
            val subscription = row.optString("subscription")
            val account = if (subscription.isNotEmpty()) {
                com.mindtravel.reduction.app.desktopcommon.host.installedSubscriptionModelPlugins
                    .firstOrNull { it.provider == subscription }
                    ?.let { com.mindtravel.reduction.runtime.model.ModelAccounts.read(it, com.mindtravel.reduction.runtime.api.CancelSignal(), refresh) }
            } else {
                // Only the choice that is saved has a saved key; an unsaved choice shows nothing yet.
                val plugin = row.optString("plugin")
                val api = if (plugin.isNotEmpty() && plugin == profile.plugin) profile.api() else null
                api?.let { com.mindtravel.reduction.runtime.model.ModelAccounts.read(modelPlugins,
                    com.mindtravel.reduction.runtime.model.AccountTarget(plugin, it.baseUrl, it.key), refresh) }
            }
            if (account != null) answer.put(role, account.toJson())
        }
        return answer.toString()
    }
    private val audioGateway: com.mindtravel.reduction.runtime.api.audio.AudioGateway =
        com.mindtravel.reduction.plugin.standard.voice.model.BoundAudioGateway(
            ::audioBinding, voiceSettings::audioHandle, modelHttp)
    private fun modelGateway() = com.mindtravel.reduction.runtime.model.DiagnosticChatGateway(
        com.mindtravel.reduction.runtime.model.RoutingChatGateway.installed(modelPlugins,
            com.mindtravel.reduction.runtime.model.ModelTransports(), modelHttp
        )
    )
    private val routingGateway = modelGateway()
    private val cardSessions = CardModelSessionFactory { cfg ->
        routingGateway.openModelSession(ChatRequest(
            apiKey = cfg.assistantApi?.key.orEmpty(), model = cfg.assistantModel, messages = emptyList(), tools = emptyList(),
            modelPlugin = cfg.assistantProfile, apiBase = cfg.assistantApi?.baseUrl.orEmpty(),
            pluginOptions = cfg.assistantApi?.pluginOptions ?: ModelPluginOptions(),
            endpoint = cfg.assistantApi?.endpoint ?: com.mindtravel.reduction.runtime.api.settings.ModelEndpoint()))
    }
    private val ttsCache = TtsCache(File(data, "tts_cache"))
    private val synthesizer = TtsSynthesizer(audioGateway, ttsCache)
    private val onMain: (() -> Unit) -> Unit = { block -> scope.launch { block() } }

    /** The machine's own loudspeakers and microphone; null when they cannot be reached, and the page stands in. */
    private val audio = SystemAudio.find(DesktopRuntime.platform.audio)
    private val microphones = DesktopRuntime.platform.audio.microphones(File(configDir, "microphone-input"))
    // Always direct: through this machine's system proxy the same handshake measured 760 ms instead of 45 ms.
    private val doubaoRealtime = DoubaoRealtime(client = okhttp3.OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).build(),
        diagnostics = { Logs.add("语音：$it") })
    private val doubaoSpeech = DoubaoSpeech(doubaoRealtime,
        { integrationConfig.voiceService().doubaoCredential }, { integrationConfig.voiceService().doubaoVoice })
    private val streamingVoice: DoubaoStreamingCapture? by lazy {
        val device = audio ?: return@lazy null
        DoubaoStreamingCapture(
            realtime = doubaoRealtime,
            recording = { frames -> device.openCapture(microphones?.captureInput(), frames) },
            active = { integrationConfig.voiceService().usesDoubao },
            credential = { integrationConfig.voiceService().doubaoCredential },
            partial = { owner, finalized, tentative ->
                if (owner == CaptureOwner.Page) page.onVoicePartial(finalized, tentative)
                else petSays(finalized + tentative, kind = "partial")
            },
            final = { owner, purpose, captureId, submission, text, traceId ->
                deliverCaptureText(owner, purpose, captureId, text, submission, traceId)
            },
            error = { owner, captureId, message ->
                if (owner == CaptureOwner.Page) page.onAsrResult(captureId, false, message) else petSays(message)
            }
        )
    }
    private val realtimeVoice by lazy {
        audio?.takeIf { DesktopRuntime.platform.audio.supportsRealtimeVoice }?.let { device ->
            desktopRealtimeVoice({ frames -> toolPlugins.localTurn(); device.openCapture(microphones?.captureInput(),frames) },
                { conversation }, { assistantToolBinding(AssistantToolExposure.LOCAL) }, diagnosticLog,
                ::releaseFailedVoiceCapture, integrationConfig) { message ->
                page.onError("voice-realtime",message)
            }
        }
    }
    private fun releaseFailedVoiceCapture(owner: String, turn: String) {
        main.execute { captures.realtimeFailed(owner,turn) }
    }
    val usesSystemAudio: Boolean get() = audio != null
    private val pageSpeech = PageSpeech(page, onMain)
    private val speech: SpeechController = SpeechController(
        voiceSettings, ReplyStreamer(synthesizer, audio?.Speech(onMain) ?: pageSpeech, scope,
            streaming = doubaoSpeech, streamingActive = { integrationConfig.voiceService().usesDoubao }), ttsCache, page
    )
    private val captures by lazy { CaptureCoordinator(audio?.let { microphone ->
        { microphone.openCapture(microphones?.captureInput()) }
    }, ::acceptCapture, realtime = realtimeVoice, streaming = streamingVoice,
        yieldOutput = { speech.stop(notify = false) },
        forceStopOutput = { audio?.forceSilence() ?: false },
        onRecordingChanged = { owner, active ->
            if (owner == CaptureOwner.Pet) page.onPointerHold(active)
            speech.hold("capture", active)
        }) }
    private val cues = SpokenCues(
        settingsRepository = voiceSettings,
        synthesizer = synthesizer,
        bundled = mapOf(
            Cue.OK to bundled("ack_done.wav"), Cue.RETRYING to bundled("cue_retrying.wav"),
            Cue.NO_NETWORK to bundled("cue_no_network.wav"), Cue.FAILED to bundled("cue_failed.wav"),
            Cue.NOT_HEARD to bundled("cue_not_heard.wav")
        ),
        sampleRate = SAMPLE_RATE,
        scope = scope
    )
    private fun activity(limit: Int): String = AgentActivity.json(limit)
    private val publicCardPrivacy = desktopPublicPrivacy(toolPlugins::publicCardPrivacy, toolPlugins.packages)
    /** Sets cards as articles: for the assistant's tool, and for the page's preview, which asks for the template in use. */
    private val articles = ArticleBuilder(
        asset = { resourceText(it) },
        assetBytes = { path -> javaClass.classLoader.getResourceAsStream(path)!!.use { it.readBytes() } },
        card = { cards.read(it) },
        privacy = publicCardPrivacy
    )
    private val cardSources = CardSources(File(configDir, "card-sources.json"))
    private val cardFiles = CardFiles(company, cards, File(data, "exports"), publicCardPrivacy)
    private val cardJobs = CardModelJobs(cardSessions, settings::load) { id, result -> page.onCardJobDone(id, result) }
    private val historyRepository = HistoryRepository(personalStore, File(data, "chat_history.json.context"))

    private val workspacesOwner = TaskHarnessOwner<Unit, TaskHarness>(
        refresh = { harness -> DesktopStartupTiming.measure("refresh") { harness.refresh() } },
        create = { DesktopStartupTiming.measure("createSelectedHarness") { assembly.open() } },
    )
    internal val workspaces: TaskHarness get() = workspacesOwner.currentOrNull() ?: workspacesOwner.start { }

    private fun taskHarnessSettings(args: JSONObject): JSONObject {
        val requested = args.optString("kind")
        require(args.isEmpty() || args.keySet() == setOf("kind") &&
            (requested == WORKSPACE_HARNESS || requested == "superagent")) {
            "The desktop has one workspace harness"
        }
        val current = workspacesOwner.currentOrNull()
        current?.refreshModelCatalog()?.get(15, java.util.concurrent.TimeUnit.SECONDS)
        return JSONObject().put("kind", WORKSPACE_HARNESS)
            .put("configuration",current?.agentConfiguration())
            .put("providers", JSONArray().put(JSONObject().put("id", WORKSPACE_HARNESS).put("label", harnessLabel(WORKSPACE_HARNESS))))
            .put("active", if (current == null) JSONObject.NULL else WORKSPACE_HARNESS)
    }

    /** The label names the harness actually selected, not whichever one used to be the default. */
    private fun harnessLabel(id: String): String = when (id) {
        "superagent-beta" -> "SuperAgent Beta"
        else -> "SuperAgent"
    }
    internal fun closeWorkspaces() {
        if (!closed.compareAndSet(false, true)) return
        val failures = mutableListOf<Throwable>()
        fun step(name: String, action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                failures += failure
                Logs.add("退出清理失败（$name）：${failure.message ?: failure.javaClass.simpleName}")
            }
        }
        step("数据清理") { dataMaintenance.close() }
        step("对话") { chat.cancel() }
        step("卡片任务") { cardJobs.close() }
        step("录音") { captures.close() }
        step("朗读") { speech.stop(false); speech.dispose() }
        step("音频") { audio?.close() }
        step("转接") { relayTunnel?.close() }
        step("插件") { toolPlugins.closeAccounts() }
        step("启动任务") { workspaceStartup.close() }
        step("工作区") { workspacesOwner.close() }
        step("旧中继监督") { LegacyRelaySupervisor.retire(DesktopRuntime.platform.paths.root, 1_000L)?.let { Logs.add(it.message) } }
        val remaining = try { ChildProcesses.terminateAll(2_000L) } catch (failure: Throwable) {
            failures += failure
            Logs.add("退出清理失败（子进程）：${failure.message ?: failure.javaClass.simpleName}")
            emptyList()
        }
        if (remaining.isNotEmpty()) {
            val failure = IllegalStateException("退出后仍有后台子进程未结束：" + remaining.joinToString(","))
            failures += failure
            Logs.add(failure.message.orEmpty())
        }
        step("诊断") { diagnosticLog.close() }
        step("个人库") { personalStore.close() }
        step("目录锁") { dataLock.close() }
        if (failures.isNotEmpty()) {
            val first = failures.first()
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    private fun openRelayTunnel(): RelayTunnel? {
        val file = File(configDir, "relay-client.json")
        if (!file.isFile) return null
        return runCatching {
            val settings = JSONObject(file.readText(Charsets.UTF_8))
            val url = settings.getString("url")
            val tokenFile = File(settings.getString("tokenFile"))
            require(tokenFile.isAbsolute && tokenFile.isFile) { "Relay token file is unavailable" }
            val token = tokenFile.readText(Charsets.UTF_8).trim()
            require(token.matches(Regex("[a-fA-F0-9]{64}"))) { "Relay desktop token is invalid" }
            RelayTunnel(url, token, { method, target, headers, body ->
                http.handleRelayPhone(method, target, headers, body)
            }, currentCredential = { sync.currentPairing()?.let { it.phone to it.relayCredential() } })
        }.getOrElse {
            Logs.add("Relay tunnel configuration invalid: ${it.javaClass.simpleName}")
            null
        }
    }

    private val relayTunnel: RelayTunnel? by lazy { openRelayTunnel() }
    private fun assistantToolBinding(exposure: AssistantToolExposure): AssistantToolBinding =
        toolPlugins.assistantTools(exposure)

    private fun currentPhoneSource() = phoneAssistant.activeSource()

    private val phoneAssistant: PhoneAssistantEndpoint = PhoneAssistantEndpoint(configDir, settings::load,
        { workspaces.scope(it) }, libraryIdentity = { sync.desktopControlIdentity() },
        sourceLibraryId = { personalStore.libraryId.value },
        pendingNotifications = { workspaces.pending(it) },
        taskRoles = { workspacesOwner.currentOrNull()?.agentConfiguration()?.optJSONObject("roles") },
        acknowledgeNotification = { source, id, receipt -> workspaces.acknowledge(source, id, receipt) },
        apiGateway = routingGateway,
        assistantTools = { AssistantToolBinding(emptyList(), emptyList()) }, taskView = ::phoneTask,
        harnessActivation = { workspaces; workspacesOwner.activation() },
        cardsThroughWorkspace = { true },
        workspaceAccess = { assistantAccess(it) { project -> workspaces.scope(project) } },
        taskControl = { action, args, authority ->
            if (action == "panel") workspaces.panel(WorkspacePanelRequest.parse(args), authority)
            else if (action in setOf("cancel", "retry", "resume"))
                workspaces.change(args.getString("project"), args.getString("id"), action, args.getString("scope"), authority)
            else if (action == "answer")
                workspaces.answer(args, requireNotNull(currentPhoneSource()), authority)
            else authority.withCurrent { phoneTask(action, args) }
        },
        createWorkspaceTools = { _, access, turn ->
            workspaces.bindAssistant(turn.origin, turn.turn, access, turn.source, turn.notify, turn.authorization)
        })
    private fun phoneTask(action: String, args: JSONObject): Any = when (action) {
        "chief-question-scope" -> workspaces.scope(args.getString("project"))
        "chief-briefing" -> workspaces.read(args.getString("project"), args.optString("question"))
        "register-question" -> {
            val harness = workspaces
            val turn = args.getString("turn")
            val project = args.getString("project")
            require(project.isEmpty() || harness.scope(project) == args.getString("scope")) { "工作区绑定已变化" }
            harness.ask(project, turn, args.getString("question"), emptyList(), args.optString("subjectContext"))
            JSONObject().put("protocol", "workspace-question").put("received", turn)
        }
        else -> workspaceTask(action, args, pairedPhone = true) ?: error("手机未获准执行此工作区操作")
    }
    private fun workspaceTask(action: String, args: JSONObject, pairedPhone: Boolean): Any? {
        val harness = workspaces
        harness.taskView(action, args, pairedPhone)?.let { result ->
            check(workspacesOwner.isCurrent(harness)) { "请求期间任务 Harness 已变化" }
            return result
        }
        val project = args.optString("project")
        val read = action in setOf("tasks", "list", "detail", "order", "receipt", "report", "report-page", "read-result")
        val expectedScope = if (pairedPhone && read) args.getString("scope") else null
        if (expectedScope != null) require(expectedScope.isNotEmpty() && expectedScope == harness.scope(project)) { "工作区绑定已变化" }
        val result = when (action) {
        "topics" -> JSONObject()
        "questions" -> harness.questions()
        "answer" -> harness.answer(args, if (pairedPhone) requireNotNull(phoneAssistant.activeSource()) else "")
        "workspaces", "directory" -> harness.workspaces()
        "tasks", "list", "detail", "order", "receipt", "report", "report-page", "read-result" ->
            harness.read(args.getString("project"), args.optString("query").ifBlank {
                args.optString("id").ifBlank { args.optString("ticket") }
            }.takeIf(String::isNotBlank), args.optLong("offset", 0))
        "cancel", "retry", "resume" -> {
            require(!pairedPhone) { "请通过 Assistant 发送工作区控制请求" }
            harness.change(args.getString("project"), args.getString("id"), action)
        }
        "question" -> harness.ask(args.getString("project"), args.getString("turn"), args.getString("question"), emptyList())
        "open-folder" -> {
            require(!pairedPhone); harness.openFolder(args.getString("project")); JSONObject().put("ok", true)
        }
        else -> null
        }
        check(workspacesOwner.isCurrent(harness)) { "请求期间任务 Harness 已变化" }
        if (expectedScope != null) require(expectedScope == harness.scope(project)) { "查询期间工作区绑定已变化" }
        return result
    }
    private val assembly: ConversationAssembly = ConversationAssembly(
        harnessId = WORKSPACE_HARNESS,
        data = data,
        settings = settings,
        history = historyRepository,
        cards = cards,
        prompts = com.mindtravel.reduction.plugin.skill.PromptPack,
        gateway = routingGateway,
        emitter = page,
        speech = speech,
        say = { cue -> audio?.play(cues.sound(cue)) ?: pageSpeech.play(0, cues.sound(cue)) },
        scope = scope,
        today = { LocalDate.now().toString() },
        services = { conversation, history ->
            DesktopHarnessServices(
                data, configDir, settings::load, settingsEditLock, personalStore, cards, publicCardPrivacy,
                routingGateway, cardSources, diagnosticLog, conversation, history,
                object : DesktopPeerAuthority {
                    override fun current(): String? = phoneAssistant.activeSource()
                    override fun <T> withCurrent(action: (String?) -> T): T = phoneAssistant.withCurrentPeer(action)
                }, { Logs.add(it) }, company,
                integrationConfig, toolPlugins,
                { page.onTasksChanged() },
                memoTool = MemoTool(memos, page),
                pendingConfirmations = { toolPlugins.pendingConfirmations() },
                answerConfirmation = { id, decision -> toolPlugins.answerConfirmation(id, decision) },
                openSettings = { target ->
                    if (settingsGuideBlocked.get()) false
                    else { page.onOpenSettings(target); true }
                })
        },
        cardsThroughWorkspace = true,
        journal = personalLog,
        diagnosticUiSubscribed = page::hasSubscribers,
        diagnosticNotificationSource = { "desktop" },
    )
    private val chat: ChatController get() = assembly.chat
    private val conversation: Conversation get() = assembly.conversation

    private val annotationReaders = java.util.concurrent.Semaphore(4)
    private val annotations = PenAnnotations(
        access = toolPlugins::annotationAccess,
        instructions = toolPlugins::annotationInstructions,
        launch = { action -> scope.launch(Dispatchers.IO) { action() } },
        transcribe = { audio ->
            val service = integrationConfig.voiceService()
            if (service.usesDoubao) {
                check(service.doubaoCredential.isNotBlank()) { "实时语音需要配置豆包 API 密钥" }
                val pcm = com.mindtravel.reduction.data.files.media.WavPcm.parse(audio)
                val listen = doubaoRealtime.listen(service.doubaoCredential) { _, _ -> }
                try {
                    var offset = 0
                    while (offset < pcm.data.size) {
                        val end = minOf(offset + 640, pcm.data.size)
                        listen.send(pcm.data.copyOfRange(offset, end))
                        offset = end
                    }
                    val heard = listen.finish()
                    (EndWords.strip(heard) ?: heard).trim()
                } catch (failure: Throwable) { listen.cancel(); throw failure }
            } else {
                val key = voiceSettings.audioHandle("asr")
                check(key.isNotBlank()) { "语音录入需要配置语音 API Key" }
                val heard = audioGateway.transcribe(key, audio)
                (EndWords.strip(heard) ?: heard).trim()
            }
        },
        submit = { id, text, png, instructions, authorized ->
            val pictures = JSONArray().put(JSONObject().put("name","圈画.png").put("mediaType","image/png").put("base64",png))
            val trace = PenAnnotations.TRACE_PREFIX + id
            conversation.submitVoice(trace, text, pictures.toString(), Conversation.TurnSkill(instructions, authorized) { answer ->
                annotationReplyStored(trace, answer)
            })
        },
        saved = { id, imageHash ->
            val trace = PenAnnotations.TRACE_PREFIX + id
            conversation.savedSkillTurn(trace)?.let { receipt ->
                if (imageHash != null && receipt.imageHash != null &&
                    receipt.imageHash != imageHash.joinToString("") { "%02x".format(it) })
                    throw PenAnnotations.Rejected(409,"草稿图像已变化")
                val answer = receipt.answer
                JSONObject().put("id",id).apply {
                    if (answer == null) put("state","error").put("message","这次圈画已提交，请在对话中查看")
                    else put("state","done").put("text",answer.take(PenAnnotations.MAX_REPLY))
                }
            }
        },
        decodePng = { bytes ->
            val decoder = javax.imageio.ImageIO.getImageReadersByFormatName("PNG").next()
            try {
                javax.imageio.stream.MemoryCacheImageInputStream(java.io.ByteArrayInputStream(bytes)).use { input ->
                    decoder.setInput(input,true,true)
                    decoder.read(0).flush()
                }
            } catch (error: java.io.IOException) {
                throw IllegalArgumentException("圈画 PNG 无效",error)
            } finally {
                decoder.dispose()
            }
        }
    )

    private fun annotationReplyStored(trace: String, answer: String?) {
        annotations.finished(trace, answer != null, answer ?: "本轮答复未能保存至对话")
    }

    /** What this computer shares with the user's phone; the phone comes to it. */
    private val installedSkins = javaClass.classLoader.getResourceAsStream("skin-catalog.json")
        ?.use(com.mindtravel.reduction.plugin.standard.settings.InstalledSkins::read)
    private val appearance = com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance(personalStore).apply {
        onChange = {
            val snapshot = export()
            currentPetSkin = installedSkins?.resolve(snapshot.optJSONObject("skin")?.optString("value"))
            page.onAppearanceChanged(snapshot.toString())
        }
    }
    @Volatile private var currentPetSkin = installedSkins?.resolve(personalStore.preferences().skin)
    private val sync = SealedPersonalExchange(personalStore)

    // ── the pet: the small figure on the desktop that stands for all this ────
    private val petListening get() = captures.isRecording(CaptureOwner.Pet)
    private data class PetLine(val id: Long, val text: String, val kind: String, val replyId: String?, val detailId: String? = null,
                               val cards: List<com.mindtravel.reduction.runtime.api.card.CardLinks.Link> = emptyList(),
                               val undos: List<com.mindtravel.reduction.runtime.api.card.CardLinks.Undo> = emptyList())
    private var petLine = PetLine(0L, "", "say", null)
    @Volatile private var petReview: Pair<String, String>? = null
    private val petWait = Object()

    /** [kind] distinguishes replies from speech ("partial", "transcript", or "dictation" for clipboard output). */
    private fun petSays(line: String, kind: String = "say", replyId: String? = null, detailId: String? = null,
                        cards: List<com.mindtravel.reduction.runtime.api.card.CardLinks.Link> = emptyList(),
                        undos: List<com.mindtravel.reduction.runtime.api.card.CardLinks.Undo> = emptyList()) = synchronized(petWait) {
        petLine = PetLine(petLine.id + 1, line.trim(), kind, replyId, detailId, cards, undos)
        petWait.notifyAll()
    }

    /**
     * What the pet should look like now, and the last thing worth a speech bubble. With [after] the
     * caller is waiting for a line newer than that: answer at once if there is one, otherwise when one
     * arrives or after about 25 seconds.
     */
    private fun petState(after: Long? = null): String {
        val line = synchronized(petWait) {
            if (after != null) {
                val deadline = System.currentTimeMillis() + 25_000L
                // The stop key follows whether the assistant is operating the desktop, so that is looked at every few seconds.
                val acting = toolPlugins.desktopActing()
                while (petLine.id == after && toolPlugins.desktopActing() == acting) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) break
                    petWait.wait(minOf(left, 3_000L))
                }
            }
            petLine
        }
        val playback = speech.playingId
        val skin = currentPetSkin
        val undos = cards.availableUndos(line.undos)
        return JSONObject().put("choices", JSONArray())
        .put("acting", toolPlugins.desktopActing())
        .put("exiting", exitStarted)
        .put("state", when {
            petListening -> "listening"
            playback != null -> "speaking"
            chat.isBusy() -> "thinking"
            else -> "idle"
        })
        .put("line", line.text).put("lineId", line.id).put("kind", line.kind).put("skin", skin)
        .putOpt("detailId", line.detailId)
        .put("cards", JSONArray(line.cards.map { JSONObject().put("title", it.title).put("href", it.href) }))
        .put("undos", JSONArray(undos.map { undo ->
            JSONObject().put("title", undo.title).put("href", undo.href).put("beforeRevision", undo.beforeRevision)
        }))
        .put("readingLine", playback != null && playback == line.replyId)
        .apply {
            installedSkins?.petAppearance(skin)?.let { palette ->
                fun color(value: Int) = String.format(java.util.Locale.ROOT, "#%06X", value and 0xffffff)
                put("replyTheme", JSONObject().put("surface", color(palette.surface))
                    .put("ink", color(palette.ink)).put("border", color(palette.border)))
            }
            petReview?.let { (id, name) -> put("reviewId", id).put("reviewCard", name) }
        }
        .put("ready", asrReady())
        .toString()
    }

    /**
     * What the user asked the assistant to operate is not asked again. A step that cannot be undone
     * is announced aloud and then goes ahead after a few seconds unless the user says to wait or
     * presses the stop key. Without voice the dialog asks instead, and nothing goes ahead by itself.
     */
    private fun askConfirmation(request: McpApprovalRequest, answer: (McpApproval) -> Unit) {
        if (!request.irreversible) {
            petSays(SpokenConfirmation.notice(request))
            answer(McpApproval.ALLOW_TASK)
            return
        }
        val spoken = audio != null && runCatching { integrationConfig.voiceService().usesDoubao }.getOrDefault(false)
        if (!spoken) { page.askApproval(request.id, request.title, request.message); return }
        val question = SpokenConfirmation.question(request)
        petSays(question)
        runCatching { speech.speak(request.id, question) }
        scope.launch {
            kotlinx.coroutines.delay(CONFIRMATION_COUNTDOWN_MILLIS)
            // Someone who has started to speak is heard out first; what they said decides.
            var spoke = false
            while (petListening && pendingConfirmationIds().contains(request.id)) { spoke = true; kotlinx.coroutines.delay(200) }
            if (spoke) kotlinx.coroutines.delay(CONFIRMATION_HEARD_OUT_MILLIS)
            if (pendingConfirmationIds().contains(request.id)) toolPlugins.answerConfirmation(request.id, "allow")
        }
    }

    private fun pendingConfirmationIds(): List<String> {
        val pending = toolPlugins.pendingConfirmations()
        return (0 until pending.length()).map { pending.getJSONObject(it).optString("id") }
    }

    /**
     * A short spoken yes or no answers the oldest waiting confirmation instead of becoming a message.
     * Anything else said while a step is waiting stops that step and goes on as an ordinary message,
     * so the step never goes ahead over something the user was saying about it.
     */
    private fun answerSpokenConfirmation(text: String): Boolean {
        val id = pendingConfirmationIds().firstOrNull() ?: return false
        val allowed = SpokenConfirmation.decision(text)
        if (allowed == null) { toolPlugins.answerConfirmation(id, "deny"); return false }
        toolPlugins.answerConfirmation(id, if (allowed) "allow" else "deny")
        petSays(if (allowed) "好，继续。" else "好，这一步不做。")
        return true
    }

    private fun deliverCaptureText(owner: CaptureOwner, purpose: CapturePurpose, captureId: String, text: String,
                                   submission: String, traceId: String? = null,
                                   diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null) {
        if (owner != CaptureOwner.Pet) {
            page.onCaptureText(captureId, submission, text)
            return
        }
        if (purpose != CapturePurpose.Dictation && answerSpokenConfirmation(text)) return
        if (purpose != CapturePurpose.Dictation) page.onUserMessageEcho(submission, text)
        deliverPetTranscript(purpose, text, { tidy(settings.load(), text, diagnostic) }) { line, kind ->
            petSays(line, kind = kind)
        }
        if (purpose != CapturePurpose.Dictation) {
            toolPlugins.localTurn()
            conversation.submitVoice(submission, text, "[]", null, traceId)
        }
    }

    /** Only committed capture receipts can enter transcription; UI loss cannot replay this operation. */
    private fun acceptCapture(submission: CaptureSubmission) {
        val id = submission.id
        val bytes = submission.audio
        val pet = submission.owner == CaptureOwner.Pet
        val dictate = submission.purpose == CapturePurpose.Dictation
        personalLog.begin(id)
        personalLog.audio(id, if (dictate) "dictate" else "talk", bytes)
        if (pet) petSays("识别中…") else page.onStatus(submission.captureId,"识别中")
        scope.launch(Dispatchers.IO) {
            VoiceTrace.mark(id, "asrstart")
            val heard = runCatching { audioGateway.transcribe(voiceSettings.audioHandle("asr"), bytes) }
            val text = heard.getOrDefault("").let { (EndWords.strip(it) ?: it).trim() }
            submission.diagnostic?.event("capture.transcription", JSONObject().put("captureId", submission.captureId)
                .put("submissionId", id).put("raw", heard.getOrDefault("")).put("text", text)
                .put("status", if (heard.isFailure) "failed" else if (text.isBlank()) "empty" else "ok"),
                if (heard.isFailure) "failed" else "ok")
            heard.exceptionOrNull()?.let { error -> submission.diagnostic?.failure("capture.transcription.failed", error,
                JSONObject().put("submissionId", id)) }
            VoiceTrace.mark(id, if (text.isBlank() || heard.isFailure) "asrfailed" else "asrend")
            when {
                heard.isFailure || text.isBlank() -> {
                    val message = if (heard.isFailure) "识别失败：" + (heard.exceptionOrNull()?.message ?: "网络不通") else "没听清，再说一遍？"
                    if (pet) petSays(message) else page.onAsrResult(submission.captureId,false,message)
                }
                else -> deliverCaptureText(submission.owner, submission.purpose, submission.captureId,
                    text, id, submission.diagnostic?.traceId, submission.diagnostic)
            }
        }
    }

    /**
     * Dictation: what was said, as one would have written it. It is not part of the conversation — no
     * history, no cards, no tools — and nothing in it is answered.
     */
    private fun tidy(settings: AppSettings, spoken: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null): String =
        com.mindtravel.reduction.runtime.model.tidyDictation(routingGateway, settings, DICTATION, spoken, diagnostic)

    init {
        page.historyReader = conversation::historyJson
        AgentActivity.onChange = { page.onAgentActivity(activity(5)) }
        // The review card for to-dos, written from the store as the phone writes it.
        val writeMemos = { cards.writeProgramCard(MemoCard.CARD, com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(MemoCard.render(memos)), MemoCard.PURPOSE) }
        memos.onChange = {
            writeMemos()
            page.onMemosChanged()
        }
        writeMemos()
        cards.onChange = page::onCardsChanged
        personalStore.observe(cardVersions::changed)
        cardVersions.changed()
        page.onEvent = { event ->
            when (event) {
                is NativeEvent.ChatError -> annotations.finished(event.id,false,event.message)
                is NativeEvent.ChatAborted -> annotations.finished(event.id,false,"本轮已停止")
                else -> Unit
            }
            when (event) {
                is NativeEvent.OpenCard -> {
                    val name = event.name
                    petReview = java.util.UUID.randomUUID().toString() to name
                }
                is NativeEvent.ChatError -> {
                    petSays(event.message)
                }
                else -> Unit
            }
        }
        startWorkspaceNotifications()
        cues.prepare()
    }

    private fun startWorkspaceNotifications() {
        conversation.onWorkspaceDeliveryReady = {
            workspacesOwner.currentOrNull()?.wake()
        }
        conversation.onReplyPreview = { playbackId, summary, detailId, cards, undos ->
            if (!petListening) petSays(summary, replyId = playbackId, detailId = detailId, cards = cards, undos = undos)
        }
        conversation.onWorkspaceDelivery = { id, text ->
            speech.autoReadIfIdle(id, text, conversation.diagnosticContextForMessage(id))
        }
    }

    internal fun dataUsage(): String = dataMaintenance.usage().toString()
    internal fun cleanupDataNow(): String = dataMaintenance.cleanup().toString()
    internal fun openExportsFolder(): Boolean {
        val folder = File(data, "exports")
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return false
        return runCatching { DesktopRuntime.platform.files.openFolder(folder); true }.getOrDefault(false)
    }

    // ── the web server ──────────────────────────────────────────────────────


    private fun saveSettings(raw: () -> String): String = com.mindtravel.reduction.plugin.standard.settings.SettingsSaveReceipt.capture { synchronized(settingsEditLock) {
            val current = settings.loadForEdit()
            val edit = com.mindtravel.reduction.plugin.standard.settings.SettingsEdit.read(raw())
            val proposed = edit.resolve(current)
            persistSettings(current, proposed, edit.context)
        } }

    private fun modelSettingsConflict(raw: () -> String): String =
        synchronized(settingsEditLock) { settings.modelSettingsConflict(raw()) }

    private val httpResources by lazy {
        DesktopHttpResources(conversation, cards, cardFiles, javaClass.classLoader, pluginHost::catalog)
    }
    private val nativeBridge by lazy {
        DesktopBridge(
            settings = settings, toolPlugins = toolPlugins, appearance = appearance,
            conversation = conversation, cardFiles = cardFiles,
            cardJobs = cardJobs, page = page,
            cardSources = cardSources, activity = ::activity, activityDetail = AgentActivity::detail,
            personalLog = personalLog, cards = cards, articles = articles, speech = speech,
            nativeAudio = { audio != null }, memos = memos, saveSettings = ::saveSettings,
            modelSettingsConflict = ::modelSettingsConflict, resourceText = ::resourceText,
            captureTrace = { captures.submissionTrace(it) },
            startupNotice = { startupNotice },
            dataUsage = ::dataUsage,
            cleanupDataNow = ::cleanupDataNow,
            detectModelEndpoint = ::detectModelEndpoint,
            modelAccounts = ::modelAccounts,
            openExportsFolder = ::openExportsFolder,
            settingsGuideBlocked = { blocked -> settingsGuideBlocked.set(blocked) }
        )
    }
    private val http by lazy {
        DesktopHttpRoutes(
            port = port, data = data, sync = sync, page = page,
            petState = ::petState, resources = httpResources, assistantAuthorization = assistantAuthorization,
            annotationReaders = annotationReaders, annotations = annotations, diagnosticLog = diagnosticLog,
            conversation = conversation, toolPlugins = toolPlugins, activeHarness = { workspaces }, microphones = microphones,
            captures = captures, settings = settings, speech = speech,
            routingGateway = routingGateway, cardSources = cardSources,
            integrationConfig = integrationConfig, phoneAssistant = phoneAssistant, chat = chat,
            cards = cards, cardFiles = cardFiles, personalStore = personalStore,
            workspaceTask = { action, args -> workspaceTask(action, args, pairedPhone = false)?.toString() },
            bridge = nativeBridge, memos = memos, appearance = appearance, pageSpeech = pageSpeech,
            answerApproval = { id, allowed -> toolPlugins.answerConfirmation(id, if (allowed) "allow" else "deny") },
            stopDesktop = {
                toolPlugins.stopDesktop().also { stopped -> if (stopped) petSays("好，停下了。说一声我再继续。") }
            },
            firstPaint = workspaceStartup::pageReady, taskHarnessSettings = ::taskHarnessSettings, saveRoleModels = { workspacesOwner.currentOrNull()?.saveRoleModels(it) ?: error("当前工作区尚未启动") }, asrReady = ::asrReady,
            onPhonePaired = { pair -> relayTunnel?.allow(pair.phone, pair.relayCredential()) },
            onPhoneRemoved = { phone -> relayTunnel?.revoke(phone) },
            requestExit = ::exitRequest,
            updatePageExitWork = ::updatePageExitWork
        )
    }

    fun handle(exchange: HttpExchange) = http.handle(exchange)
    internal fun handlePhone(exchange: HttpExchange) = http.handlePhone(exchange)

    private fun persistSettings(current: AppSettings, proposed: AppSettings, context: JSONObject? = null,
                                beforeCommit: (AppSettings, AppSettings) -> Unit = { _, _ -> }): String {
        var committed: String? = null
        fun save() {
            committed = settings.save(proposed, current, context, beforeCommit)
        }
        val harness = workspacesOwner.currentOrNull()
        if (harness == null) save() else harness.updatePermissions(current, proposed, ::save)
        harness?.refresh()
        chat.cancelUnauthorized()
        scope.launch { if (harness != null && workspacesOwner.isCurrent(harness)) harness.deliverQueuedAnswers() }
        cues.prepare()
        return checkNotNull(committed)
    }

    private fun updateWorkspaceAccess(project: String, expectedRoot: String, writable: Boolean) {
        synchronized(settingsEditLock) {
            val current = settings.loadForEdit()
            val binding = requireNotNull(current.agentDirectories.singleOrNull { it.projectId == project }) { "工作区绑定已变化" }
            require(DesktopRuntime.platform.paths.localPath(binding.path).canonicalFile == DesktopRuntime.platform.paths.localPath(expectedRoot).canonicalFile) {
                "工作区目录已变化，请重新读取当前绑定"
            }
            if (binding.writable == writable) return
            val proposed = current.copy(agentDirectories = current.agentDirectories.map {
                if (it.projectId == project)
                    it.copy(access = if (writable) com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission.WRITE
                        else com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission.READ)
                else it
            })
            persistSettings(current, proposed)
        }
    }

    private fun resourceText(name: String): String =
        javaClass.classLoader.getResourceAsStream(name)!!.use { String(it.readBytes(), Charsets.UTF_8) }

    private fun bundled(name: String): ByteArray =
        WavPcm.parse(javaClass.classLoader.getResourceAsStream(name)!!.use { it.readBytes() }).data

    private companion object {
        /** Time to say the announcement plus about three seconds in which the user can say to wait. */
        const val CONFIRMATION_COUNTDOWN_MILLIS = 7_000L
        /** After the user stops speaking, how long their words get to arrive before the step goes ahead. */
        const val CONFIRMATION_HEARD_OUT_MILLIS = 4_000L
        const val SAMPLE_RATE = 24_000

        /** What the model is asked to do with a dictation. */
        val DICTATION get() = com.mindtravel.reduction.plugin.skill.PromptPack.resource(
            com.mindtravel.reduction.runtime.model.DICTATION_PROMPT_ID).body

    }
}
