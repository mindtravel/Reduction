package com.mindtravel.reduction.platform.android.app


import com.mindtravel.reduction.runtime.api.events.NativeEvent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.Looper
import com.mindtravel.reduction.R
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.export.ArticleBuilder
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.sync.PhoneSync
import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.plugin.standard.chat.conversation.acceptWorkspaceNotification
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.platform.android.mika.MikaPhoneSettings
import com.mindtravel.reduction.plugin.standard.tasks.MemoCard
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.platform.android.memo.data.MemoStoreProvider
import com.mindtravel.reduction.platform.android.pc.ui.PcController
import com.mindtravel.reduction.platform.android.settings.data.SettingsRepository
import com.mindtravel.reduction.platform.android.update.PairedUpdateSource
import com.mindtravel.reduction.platform.android.voice.AckCue
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.platform.android.voice.PushToTalkSession
import com.mindtravel.reduction.platform.android.voice.RecordingController
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.plugin.standard.voice.SpokenCues
import com.mindtravel.reduction.platform.android.voice.TurnListener
import com.mindtravel.reduction.platform.android.voice.TurnRecorder
import com.mindtravel.reduction.platform.android.voice.VoiceRuntime
import com.mindtravel.reduction.platform.android.voice.WakeControl
import com.mindtravel.reduction.platform.android.voice.wake.WakeWordBus
import com.mindtravel.reduction.platform.android.voice.wake.WakeWordService
import com.mindtravel.reduction.platform.android.audio.AndroidAudioSessionCoordinator
import com.mindtravel.reduction.platform.android.audio.AudioQueue
import com.mindtravel.reduction.platform.android.audio.AudioRoutes
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy
import com.mindtravel.reduction.platform.android.audio.AudioTrackSink
import com.mindtravel.reduction.platform.android.audio.HeadsetMicController
import com.mindtravel.reduction.platform.android.audio.MediaButtons
import com.mindtravel.reduction.platform.android.audio.PcmPlayer
import com.mindtravel.reduction.data.files.media.WavPcm
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.platform.android.audio.WavRecorder
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.platform.android.pc.SshPcClient
import com.mindtravel.reduction.platform.android.model.voice.RollingAsr
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.platform.android.model.voice.VoiceDetector
import com.mindtravel.reduction.platform.android.model.wake.KeywordSpotterModel
import com.mindtravel.reduction.platform.android.ui.launcher.LauncherSkinIcon
import com.mindtravel.reduction.platform.android.ui.overlay.CardOverlay
import com.mindtravel.reduction.platform.android.ui.overlay.PetCardAccess
import com.mindtravel.reduction.platform.android.ui.overlay.PetGestures
import com.mindtravel.reduction.platform.android.ui.overlay.PetOverlay
import com.mindtravel.reduction.platform.android.ui.overlay.PetCaptureActivity
import com.mindtravel.reduction.platform.android.ui.overlay.PetHost
import com.mindtravel.reduction.platform.android.ui.overlay.PetMicrophoneAccess
import com.mindtravel.reduction.platform.android.ui.overlay.PetMicrophoneActivity
import com.mindtravel.reduction.platform.android.ui.overlay.PetMicrophoneService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.time.LocalDate

/**
 * Everything a conversation needs, living as long as the process does — not as long as
 * a screen does. The wake word service keeps the process alive; this is what answers
 * when the wake word is heard, whether or not any UI exists at that moment.
 *
 * A UI attaches through [ui] to show what is going on and to send the user's taps. It
 * owns nothing here and can come and go.
 */
class AppCore private constructor(private val context: Context) {
    init {
        val config = File(context.filesDir,"config")
        com.mindtravel.reduction.runtime.permissions.WorkflowPolicy.useConfig(config)
        com.mindtravel.reduction.plugin.skill.PromptSources.configure(config)
        for (name in listOf("cloud-pairing.v1", "account-session.v1")) File(context.noBackupFilesDir, name).delete()
        File(context.filesDir, "recordings").deleteRecursively()
        context.deleteSharedPreferences("reduction-computer-transport")
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val ui = UiLink(context)
    private val voiceEvents = object : EventSink {
        @Volatile var overlay: EventSink? = null

        override fun emit(event: NativeEvent) {
            ui.emit(event)
            overlay?.emit(event)
        }
    }

    private val packages = com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages(File(context.filesDir,"config"))
    /** One process-wide audio-session coordinator: input, output focus and communication route. */
    internal val audioSessions = AndroidAudioSessionCoordinator()
    val devices = com.mindtravel.reduction.platform.android.audio.AndroidDeviceProviders(context,packages,audioSessions)
    private val personalStore = context.filesDir.let { directory ->
        startupPhase("personalLibrary") {
            com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary(directory) { AndroidLedger(File(directory, com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE)) }
        }
    }
    val librarySettings = com.mindtravel.reduction.plugin.standard.settings.LibrarySettings(personalStore)
    val settingsRepository = startupPhase("settings") { SettingsRepository(context, librarySettings) }
    private val mika = MikaPhoneSettings(settingsRepository, scope)
    init { packages.bindLibrary(librarySettings) }
    val cardRepository = CardRepository(personalStore, File(context.filesDir, ".cards-render"))
    init { com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards.bind(cardRepository, com.mindtravel.reduction.plugin.skill.PromptSources) }

    /** To-dos, their times and their reminders: the memo plugin, and the only place they are kept. */
    val memoStore = MemoStore(personalStore)
    val alarms get() = devices.alarms

    init {
        MemoStoreProvider.provider = { memoStore }
    }

    /** One card can float over other apps; see [CardOverlay]. */
    val cardOverlay = CardOverlay(context, cardRepository)
    private val historyRepository = HistoryRepository(personalStore, File(context.filesDir, "chat_history.json.context"))

    // ── hardware ────────────────────────────────────────────────────────────
    internal val newMicrophone: () -> PcmInput = { devices.newMicrophone(AudioSessionPolicy.Owner.TURN) }
    internal fun microphone(owner: AudioSessionPolicy.Owner): PcmInput = devices.newMicrophone(owner)
    internal val headsetMic = HeadsetMicController(context, audioSessions, devices)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioQueue = AudioQueue(AudioTrackSink()) { callback -> mainHandler.post(callback) }
    private val pcmPlayer = PcmPlayer(context, audioQueue, scope, audioSessions)
    private val sealedExchange = SealedPersonalExchange(personalStore)
    private val sshGateway: PcGateway = SshPcClient(context)
    private val relayClient = com.mindtravel.reduction.platform.android.sync.PhoneRelayClient()
    private val computer = com.mindtravel.reduction.platform.android.sync.ComputerGateway(
        sshGateway, relayClient, sealedExchange
    ) { com.mindtravel.reduction.runtime.api.materials.BlobHash.of(sshGateway.publicKey().trim().toByteArray(Charsets.UTF_8)).value }
    private val pcGateway: PcGateway = computer
    /** The author's private log: exchanges, the audio of each, and what the app did. */
    val diagnosticLog = startupPhase("diagnostics") {
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.configure(
            File(context.filesDir, "diagnostics"),
            build = javaClass.getResourceAsStream("/reduction-source-version.txt")?.bufferedReader()?.use { it.readText().trim() } ?: "unknown",
            recoveryExecutor = java.util.concurrent.Executor { recovery ->
                kotlin.concurrent.thread(isDaemon = true, name = "diagnostic-history") {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    startupPhase("diagnosticHistory") { recovery.run() }
                }
            },
            warning = { warning -> ui.onError("diagnostic-storage", warning.optString("message", "诊断日志空间不足或保存失败，请迁移日志目录；已有记录不会自动删除。")) }
        )
    }
    val personalLog = com.mindtravel.reduction.logging.audit.PersonalLog(File(context.filesDir, "personal-log"))

    // ── models ──────────────────────────────────────────────────────────────
    private fun AppSettings.pcProfile() = computer.profile(PcProfile(pcHost, pcPort, pcUser))

    private val modelHttp = com.mindtravel.reduction.runtime.http.ModelHttp(
        baseUrl = com.mindtravel.reduction.runtime.api.settings.ModelPlugins.defaultBase("deepseek"),
        log = com.mindtravel.reduction.logging.diagnostics.Logs::add)
    private val audioGateway: com.mindtravel.reduction.runtime.api.audio.AudioGateway =
        com.mindtravel.reduction.plugin.standard.voice.model.DeepSeekAudioApi(modelHttp)
    private val routingGateway = com.mindtravel.reduction.runtime.model.DiagnosticChatGateway(
        com.mindtravel.reduction.runtime.model.RoutingChatGateway.installed(modelHttp))
    private val ttsCache = TtsCache(File(context.cacheDir, "tts_cache"))
    private val ttsSynthesizer = TtsSynthesizer(audioGateway, ttsCache)

    // ── features: voice ─────────────────────────────────────────────────────
    private val spokenCues = SpokenCues(
        settingsRepository = settingsRepository,
        synthesizer = ttsSynthesizer,
        bundled = mapOf(
            Cue.OK to cueSound(context, R.raw.ack_done),
            Cue.RETRYING to cueSound(context, R.raw.cue_retrying),
            Cue.NO_NETWORK to cueSound(context, R.raw.cue_no_network),
            Cue.FAILED to cueSound(context, R.raw.cue_failed),
            Cue.NOT_HEARD to cueSound(context, R.raw.cue_not_heard)
        ),
        sampleRate = AudioQueue.SAMPLE_RATE,
        scope = scope
    )
    private val ackCue = AckCue(
        queue = audioQueue,
        sounds = AckCue.Sounds(
            spoken = spokenCues::sound,
            hum = sound(context, R.raw.ack_hum, channels = 2),
            humStereo = true,
            // 4 dB above the recording: the same 24 dB under full scale instead of 20.
            humGain = 1.585f
        ),
        scope = scope,
        describeOutput = { AudioRoutes.describe(context) }
    )
    val speech = SpeechController(settingsRepository, ReplyStreamer(ttsSynthesizer, pcmPlayer, scope, com.mindtravel.reduction.platform.android.model.voice.AndroidTts(context, ttsCache)::openVoice), ttsCache, ui)
    private val voiceTraces = java.util.concurrent.ConcurrentHashMap<String, String>()
    internal fun voiceTraceFor(id: String): String? = voiceTraces[id]
    private fun bindVoiceTrace(id: String, trace: String) {
        voiceTraces[id] = trace
        while (voiceTraces.size > 256) voiceTraces.keys.firstOrNull()?.let(voiceTraces::remove)
    }
    private val pushToTalk = PushToTalkSession(
        settingsRepository = settingsRepository,
        audioGateway = audioGateway,
        wavRecorder = WavRecorder(microphone(AudioSessionPolicy.Owner.PUSH_TO_TALK), sessions = audioSessions),
        keepRecording = ::keepAudioForLog,
        emitter = voiceEvents,
        scope = scope,
        onActiveChange = { speech.hold("push-to-talk", it) },
        onCaptureBound = ::bindVoiceTrace
    )
    val recording = RecordingController(ui, pushToTalk, voiceEvents)

    // ── features: chat ──────────────────────────────────────────────────────
    private val cardSessions = com.mindtravel.reduction.plugin.standard.cards.model.CardModelSessionFactory { cfg ->
        routingGateway.openModelSession(com.mindtravel.reduction.runtime.model.ChatRequest(
            apiKey = cfg.assistantApi?.key.orEmpty(), model = cfg.assistantModel, messages = emptyList(), tools = emptyList(),
            modelPlugin = cfg.assistantProfile, apiBase = cfg.assistantApi?.baseUrl.orEmpty(),
            pluginOptions = cfg.assistantApi?.pluginOptions ?: com.mindtravel.reduction.runtime.api.model.ModelPluginOptions(),
            endpoint = cfg.assistantApi?.endpoint ?: com.mindtravel.reduction.runtime.api.settings.ModelEndpoint()))
    }
    val cardJobs = com.mindtravel.reduction.plugin.standard.cards.model.CardModelJobs(cardSessions, settingsRepository::load) { id, result -> ui.onCardJobDone(id, result) }

    private val chatEngine: ChatEngine = ChatSession(routingGateway)
    /** Sets cards as articles: for the assistant's tool, and for the page's preview, which asks for the template in use. */
    private val publicProjection = com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy.builtIn(
        { path -> context.assets.open(path).bufferedReader().use { it.readText() } },
        { packages.selected("public-card",null) }, packages
    )

    fun mikaPhoneSettings(raw: String): String = mika.manage(raw)

    private fun supportsPackage(manifest: org.json.JSONObject) = manifest.getString("kind") !in setOf("harness","model") &&
        manifest.getJSONObject("provider").optString("type") != "gaze"

    @Synchronized fun capabilitySettings(raw: String): String {
        require(raw.toByteArray().size <= 65536)
        val args = org.json.JSONObject(raw)
        if (args.length() == 1 && args.optString("action") == "audioStatus") return devices.audioStatus().toString()
        if (args.length() > 0) {
            val priorAlarm = devices.binding("reminder")
            val id = args.optString("id")
            val local = devices.rows().firstOrNull { it.getString("id") == id }
            val group = local?.getString("exclusiveGroup") ?: args.optJSONObject("manifest")?.optJSONObject("provider")?.optString("type")
                ?: packages.installed().find { it.id == id }?.group
            if (group == "reminder") alarms.cancel()
            try {
                if (local != null) {
                    require(args.keys().asSequence().toSet() == setOf("id","enabled") && args.get("enabled") is Boolean)
                    devices.select(id,args.getBoolean("enabled"))
                    if (group == com.mindtravel.reduction.platform.android.audio.RecordingPriority.GROUP)
                        WakeWordService.refreshHeadset(context)
                }
                else packages.manage(args,::supportsPackage)
            } finally {
                if (group == "reminder" || priorAlarm != devices.binding("reminder")) alarms.reschedule(memoStore)
                devices.refreshCaptures()
            }
        }
        return org.json.JSONArray(devices.rows() + packages.summaries(::supportsPackage)).toString()
    }

    fun publicCardPrivacy(selection: String = ""): String {
        if (selection.startsWith("ext-")) {
            require(packages.installed().any { it.id == selection && it.kind == "privacy" })
            packages.manage(org.json.JSONObject().put("id",selection).put("enabled",true))
        } else if (selection.isNotEmpty()) {
            val id = publicProjection.profile(selection)
            if (packages.active("public-card") != null) packages.clearGroup("public-card")
            librarySettings.select("public-card",id)
        }
        return packages.selected("public-card",null) ?: publicProjection.profile()
    }

    val articles = ArticleBuilder(
        asset = { path -> context.assets.open(path).bufferedReader().use { it.readText() } },
        assetBytes = { path -> context.assets.open(path).use { it.readBytes() } },
        card = { name -> cardRepository.read(name) },
        privacy = publicProjection
    )

    fun pairedModelAvailability() = workspaceControl.modelAvailability()

    fun taskRead(id:String, operation:String, raw:String) {
        val change = when (operation) {
            "join-relay", "join-tailscale" -> pc.beginConnectionChange()
            else -> null
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val value = if (change != null) {
                    pc.changeConnection(change) { signal, current ->
                        val args = org.json.JSONObject(raw)
                        when (operation) {
                            "join-relay" -> {
                                phoneSync.joinRelay(args.getString("code"), stillCurrent = current, cancellation = signal)
                                settingsRepository.update { it.copy(pcHost = "", pcPort = PcProfile("", user = "").port, pcUser = "") }
                                pc.profileChanged()
                            }
                            "join-tailscale" -> {
                                val host = args.getString("host").trim()
                                val user = args.getString("user").trim()
                                val hostKey = args.getString("hostKey").trim()
                                val port = args.getInt("port")
                                require(host.isNotEmpty() && user.isNotEmpty() && port in 1..65535 &&
                                    hostKey.matches(Regex("SHA256:[A-Za-z0-9+/]{43}=?"))) { "Tailscale 路由无效" }
                                val profile = PcProfile(host, port, user)
                                val previousKey = pcGateway.pairedHostKey(profile)
                                try {
                                    pcGateway.confirmHostKey(profile, hostKey)
                                    pcGateway.connect(profile, signal)
                                    phoneSync.joinWithCode(args.getString("code"), sshRoute = profile,
                                        stillCurrent = current, cancellation = signal)
                                    settingsRepository.update { it.copy(pcHost = host, pcPort = port, pcUser = user) }
                                    pc.profileChanged()
                                } catch (failure: Exception) {
                                    runCatching { pcGateway.close() }
                                    runCatching { pcGateway.restoreHostKey(profile, previousKey) }
                                    throw failure
                                }
                            }
                            else -> error("未知的配对方式")
                        }
                    }
                    true
                } else workspaceControl.readTasks(operation, org.json.JSONObject(raw))
                org.json.JSONObject().put("value", value)
            }.getOrElse {
                org.json.JSONObject().put("error", it.message?.take(240) ?: "读取工作区失败")
            }
            ui.onTaskRead(id, result.toString())
        }
    }

    private val chatController:ChatController = ChatController(
        nativeWorkspaces = true,
        capabilities = { cfg,turn,text,origin,signal ->
            val available = workspaceControl.assistantCapabilities(cfg.pcProfile(),turn,text,origin,signal) { packages.tools(packages.installed()) }
            val local = mika.tools()
            val names = local.map { it.spec.name }.toSet()
            available.copy(extensions = available.extensions.filterNot { it.spec.name in names } + local)
        },
        consultation = { cfg,workspace,question -> workspaceControl.workspaceBriefing(cfg.pcProfile(),workspace,question) },
        onWorkspaceQuestion = { cfg,workspace,binding,turn,question,request ->
            workspaceControl.rememberWorkspaceQuestion(cfg.pcProfile(),workspace,binding,turn,question,request)
        },
        settingsRepository = settingsRepository,
        pairedApi = { cfg, model -> workspaceControl.apiGateway(cfg.pcProfile(),model)?.let { ChatSession(com.mindtravel.reduction.runtime.model.DiagnosticChatGateway(it)) } },
        pairedModelAvailability = { workspaceControl.modelAvailability() },
        chatEngine = chatEngine,
        speech = speech,
        say = ackCue::say,
        emitter = ui,
        scope = scope
    )
    val conversation = Conversation(
        settingsRepository = settingsRepository,
        history = historyRepository,
        cards = cardRepository,
        prompts = com.mindtravel.reduction.plugin.skill.PromptPack,
        chat = chatController,
        emitter = ui,
        today = { LocalDate.now().toString() },
        journal = personalLog
    )

    private val installedSkins by lazy {
        context.assets.open("skin-catalog.json").use(com.mindtravel.reduction.plugin.standard.settings.InstalledSkins::read)
    }
    private val launcherSkinIcon by lazy { LauncherSkinIcon(context) }
    internal val petGestures = PetGestures()

    /** The pet that floats over other apps once the system allows drawing over them. */
    val petOverlay: PetOverlay by lazy {
        val host = object : PetHost {
            override fun openPinnedCard(): PetCardAccess = cardOverlay.revealFromPet()

            override fun requestCapture(token: String) {
                context.startActivity(Intent(context, PetCaptureActivity::class.java)
                    .putExtra(PetCaptureActivity.TOKEN, token)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }

            override fun microphoneAccess(): PetMicrophoneAccess = when {
                settingsRepository.load().apiKey.isBlank() -> PetMicrophoneAccess.MISSING_KEY
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED -> PetMicrophoneAccess.NO_PERMISSION
                else -> PetMicrophoneAccess.READY
            }

            override fun requestMicrophone(id: String) {
                context.startActivity(Intent(context, PetMicrophoneActivity::class.java)
                    .putExtra(PetMicrophoneService.SESSION, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }

            override fun startRecording(id: String, captureEnded: () -> Unit) =
                recording.startGrantedRecording(id, captureEnded)

            override fun stopAndTranscribe(id: String) = recording.stopAndTranscribe(id)
            override fun cancelRecording(id: String) = recording.cancelRecording(id)
            override fun sendVoice(id: String, text: String) = conversation.submitVoice(id, text, "[]", null, voiceTraceFor(id))
            override fun sendText(text: String) = conversation.submit(text)
            override fun tidy(text: String, done: (Result<String>) -> Unit) {
                scope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        com.mindtravel.reduction.runtime.model.tidyDictation(
                            routingGateway,
                            settingsRepository.load(),
                            com.mindtravel.reduction.plugin.skill.PromptPack.resource(
                                com.mindtravel.reduction.runtime.model.DICTATION_PROMPT_ID).body,
                            text
                        )
                    }
                    scope.launch { done(result) }
                }
            }
        }
        val skin = installedSkins.petAppearance(personalStore.preferences().skin)
        PetOverlay(context, host, skin, petGestures::action).also {
            voiceEvents.overlay = it
        }
    }

    private val turnListener = TurnListener(
        audioGateway = audioGateway,
        recorder = TurnRecorder(
            capture = microphone(AudioSessionPolicy.Owner.TURN),
            voice = VoiceDetector.create(context),
            endWordSpotter = KeywordSpotterModel(context, KeywordSpotterModel.Language.CHINESE),
            onCaptureBound = ::bindVoiceTrace,
        ),
        headsetMic = headsetMic,
        keepRecording = ::keepAudioForLog,
        rollingAsr = RollingAsr(audioGateway, scope),
        scope = scope
    )

    val voice = VoiceRuntime(
        settingsRepository = settingsRepository,
        permissions = ui,
        hasHeadsetOutput = { AudioRoutes.hasHeadsetOutput(context) },
        wake = object : WakeControl {
            override fun pause() {
                mainHandler.post { WakeWordService.pause(context) }
            }

            override fun resume() {
                mainHandler.post { WakeWordService.resume(context) }
            }
        },
        cue = ackCue,
        capture = turnListener,
        isPushToTalkActive = pushToTalk::isActive,
        submit = { id, text -> conversation.submitVoice(id, text, "[]", null, voiceTraceFor(id)) },
        abortReply = { conversation.interrupt() },
        emitter = ui,
        scope = scope,
        onActiveChange = { speech.hold("voice", it) }
    ).also { chatController.observer = it }

    fun updateInstallBlockReason(): String? = when {
        cardOverlay.hasUnfinishedEdit() -> "悬浮卡片仍在编辑，请先保存或结束编辑，再安装更新"
        pushToTalk.isActive() -> "正在录音或识别语音，请结束后再点安装更新"
        voice.state.phase != com.mindtravel.reduction.platform.android.voice.VoiceState.IDLE ->
            "正在进行语音对话，请结束后再点安装更新"
        conversation.isBusy() -> "正在发送或处理回复，请结束后再点安装更新"
        else -> null
    }

    private val mediaButtons = MediaButtons(context) { voice.onHeadsetGesture() }

    /** A worker's result reaches the conversation by itself, in a quiet moment. */
    // ── features: pc ────────────────────────────────────────────────────────
    val pc = PcController(
        settingsRepository = settingsRepository,
        pcGateway = pcGateway,
        emitter = ui,
        scope = scope,
        verifyRelay = { profile, signal -> workspaceControl.verifyConnection(profile, signal) },
        currentConfig = {
            val profile = settingsRepository.load().pcProfile()
            com.mindtravel.reduction.platform.android.pc.ui.PcConnectionConfig(
                profile, profile == com.mindtravel.reduction.platform.android.sync.ComputerGateway.PROFILE)
        }
    )


    /** The conversation, cards and to-dos, shared with the computer whenever the phone is connected to it. */
    val appearance = com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance(personalStore)
    private val workspaceControl: PhoneWorkspaceControl = PhoneWorkspaceControl(
        sealedExchange, pcGateway, { settingsRepository.load().pcProfile() },
        File(context.filesDir,"workspace-questions"),
        { event ->
            if (event.optString("protocol") == ConversationDeliveryProtocol.PROTOCOL &&
                event.optString("conversationId") != com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION) false
            else conversation.acceptWorkspaceNotification(event)
        }, { phoneSync.changed() },
        connectionGeneration = pc::generation, connectionFailed = pc::requestFailed,
        taskModelsChanged = ui::onPcTaskModelsChanged,
        notificationReceipt = { event ->
            if (event.optString("protocol") != ConversationDeliveryProtocol.PROTOCOL) null
            else historyRepository.workspaceDeliveryReceipt(event.getString("id"), event.getString("originMessageId"),
                event.getLong("originAt"), event.getString("targetSource"), event.getString("recipientSource"), event.getString("libraryId"))
        },
        synchronizeOriginal = { profile, hostKey, peer, origin, signal ->
            com.mindtravel.reduction.plugin.standard.chat.history.synchronizeWorkspaceOriginal(personalStore, origin, signal) {
                phoneSync.synchronizeAttachments(profile, hostKey, peer, signal)
            }
        }
    )
    val updateSource = PairedUpdateSource(pcGateway, workspaceControl.endpoints,
        { settingsRepository.load().pcProfile() }, computer::currentPairing)
    internal val phoneSync: PhoneSync = PhoneSync(
        sealedExchange, pcGateway, settingsRepository, scope,
        onApplied = { result ->
            if (result.cards.isNotEmpty())
                runCatching { cardRepository.recordChangeSource(result.cards,
                    com.mindtravel.reduction.plugin.standard.cards.CardChangeSource.device(pairedComputerName())) }
            cardRepository.onChange("")
            devices.afterExchange(memoStore)
            conversation.reloadPersonalMessages()
            writeMemoCard()
            ui.onMemosChanged()
            appearance.onChange()
            if (result.conflicts.isNotEmpty()) ui.onPersonalConflict(result.conflicts.size)
        },
        onControlReady = workspaceControl::drain, reconnect = pc::retryPairedConnection,
        profileRevision = settingsRepository::pcProfileRevision,
        onLibraryStateChanged = {
            ui.onPcLibraryState()
        },
        onLibraryProgressChanged = ui::onPcLibraryState,
        endpoints = workspaceControl.endpoints,
        computer = computer
    )

    fun connectSavedComputer() {
        pc.connectSaved()
        phoneSync.changed()
    }

    /** The existing connection profile names the paired computer; relay profiles carry no name. */
    private fun pairedComputerName(): String? = settingsRepository.load().let {
        com.mindtravel.reduction.platform.android.sync.pairedComputerName(
            computer.profile(PcProfile(it.pcHost, it.pcPort, it.pcUser)))
    }

    private fun writeMemoCard() {
        cardRepository.writeProgramCard(MemoCard.CARD, com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(MemoCard.render(memoStore)), MemoCard.PURPOSE)
    }

    init {
        // The wake word reaches the conversation directly: no screen is involved.
        WakeWordBus.listener = {
            WakeWordBus.consumePending()
            voice.onWakeWord()
        }
        if (WakeWordBus.consumePending()) voice.onWakeWord()
        // The review card is written from the to-dos whenever they change, and the alarms follow them.
        val writeMemos = {
            writeMemoCard()
            mainHandler.post { runCatching { alarms.reschedule(memoStore) } }
        }
        memoStore.onChange = {
            writeMemos()
            ui.onMemosChanged()
        }
        startupPhase("memo") { writeMemos() }
        // A change made on the card is the user's own: the to-dos are read again afterwards.
        cardRepository.onChange = { changes ->
            cardOverlay.onCardChanged(changes)
            ui.onCardsChanged(changes)
        }
        audioSessions.onCaptureInterrupted = { owner ->
            if (owner == AudioSessionPolicy.Owner.PUSH_TO_TALK) pushToTalk.interruptFromSystem()
        }
        audioSessions.permissionAllowed = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        startupPhase("mediaButtons") { mediaButtons.start() }
        appearance.onChange = {
            mainHandler.post {
                val snapshot = appearance.export()
                val selectedSkin = snapshot.optJSONObject("skin")?.optString("value")
                petOverlay.setSkin(installedSkins.petAppearance(selectedSkin))
                launcherSkinIcon.apply(installedSkins.resolve(selectedSkin))
                ui.onAppearanceChanged(snapshot.toString())
            }
        }
        launcherSkinIcon.apply(installedSkins.resolve(personalStore.preferences().skin))
        conversation.onWorkspaceDeliveryReady = phoneSync::changed
        conversation.onWorkspaceDelivery = { id, text ->
            mainHandler.post { speech.autoReadIfIdle(id, text, conversation.diagnosticContextForMessage(id)) }
        }
        settingsRepository.onPcProfileChanged = { pc.profileChanged(); phoneSync.pcProfileChanged() }
        personalStore.observe(phoneSync::changed)
        pc.onConnectionReady = phoneSync::changed
        startupPhase("phoneSyncSchedule") { phoneSync.start() }
        startupPhase("spokenCuesSchedule") { spokenCues.prepare() }
        Logs.add("Core started")
    }

    /** A recording the user made, kept privately under its exchange. */
    private fun keepAudioForLog(session: String, kind: String, wav: ByteArray, heard: String) {
        val recording = com.mindtravel.reduction.data.files.RecordingFiles.allocate(System.currentTimeMillis(),kind)
        personalLog.audio(session, recording, wav, heard)
    }

    /** A script that runs on the computer, as bundled with the app. */
    private fun harnessScript(context: Context, name: String): String =
        context.assets.open("harness/$name").bufferedReader().use { it.readText() }

    /** A bundled cue as PCM. The cues are 24 kHz mono, the audio queue's own format. */
    private fun cueSound(context: Context, resId: Int): ByteArray = sound(context, resId, channels = 1)

    private fun sound(context: Context, resId: Int, channels: Int): ByteArray {
        val pcm = context.resources.openRawResource(resId).use { WavPcm.parse(it.readBytes()) }
        check(pcm.sampleRate == AudioQueue.SAMPLE_RATE && pcm.channels == channels) { "sound $resId is not 24 kHz with $channels channel(s)" }
        return pcm.data
    }

    companion object {
        @Volatile
        private var instance: AppCore? = null

        /** The one core of this process, created on first use. Call from the main thread. */
        fun get(context: Context): AppCore = instance ?: synchronized(this) {
            instance ?: AppCore(context.applicationContext).also { instance = it }
        }
    }
}
