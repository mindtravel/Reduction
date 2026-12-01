package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.events.NativeEvent
import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.core.host.ToolApprovalHost
import com.mindtravel.reduction.core.journal.PersonalLog
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.desktop.integrations.IntegrationConfig
import com.mindtravel.reduction.desktop.integrations.Integrations
import com.mindtravel.reduction.feature.chat.data.CardDocument
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.data.HistoryRepository
import com.mindtravel.reduction.feature.article.ArticleBuilder
import com.mindtravel.reduction.feature.memo.MemoCard
import com.mindtravel.reduction.feature.memo.data.MemoStore
import com.mindtravel.reduction.personal.SealedPersonalExchange
import com.mindtravel.reduction.feature.chat.model.ChatSession
import com.mindtravel.reduction.feature.chat.ui.acceptChiefNotification
import com.mindtravel.reduction.feature.chat.model.tools.AgentActivity
import com.mindtravel.reduction.feature.chat.model.tools.AgentRuns
import com.mindtravel.reduction.feature.chat.model.tools.AgentWorkflow
import com.mindtravel.reduction.feature.chat.model.tools.AgentRunMonitor
import com.mindtravel.reduction.core.tool.SshStaffExecutor
import com.mindtravel.reduction.feature.chat.ui.ChatController
import com.mindtravel.reduction.feature.chat.ui.Conversation
import com.mindtravel.reduction.feature.voice.Cue
import com.mindtravel.reduction.feature.voice.EndWords
import com.mindtravel.reduction.feature.voice.ReplyStreamer
import com.mindtravel.reduction.feature.voice.SpeechController
import com.mindtravel.reduction.feature.voice.SpokenCues
import com.mindtravel.reduction.hardware.audio.WavPcm
import com.mindtravel.reduction.hardware.pc.PcProfile
import com.mindtravel.reduction.model.DeepSeekHttp
import com.mindtravel.reduction.model.ModelGraph
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ChatRequest
import com.mindtravel.reduction.model.chat.ChatStreamEvent
import com.mindtravel.reduction.model.chat.Role
import com.mindtravel.reduction.model.voice.TtsCache
import com.mindtravel.reduction.model.voice.TtsSynthesizer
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import com.mindtravel.reduction.core.VoiceTrace
import java.util.concurrent.atomic.AtomicLong
import com.mindtravel.reduction.core.settings.LibraryAppearance
import com.mindtravel.reduction.diagnostics.DiagnosticLog
import com.mindtravel.reduction.feature.cards.model.CardModelSessionFactory
import com.mindtravel.reduction.feature.cards.model.PdfTranslation
import com.mindtravel.reduction.model.chat.ModelPluginOptions
import com.mindtravel.reduction.model.chat.openModelSession
import java.util.concurrent.Semaphore

class Desktop(private val data: File, val configDir: File, private val port: Int = 8780) : ToolApprovalHost {
    private val windowsAccount by lazy { WindowsAccountHttp(configDir) { personalStore.libraryId.value } }
    private val workspaceStartup = WorkspaceStartup(::recoverWorkspaces) { Logs.add("工作区启动恢复失败：" + it.javaClass.simpleName) }
    internal fun serverReady() = workspaceStartup.serverReady()
    private fun recoverWorkspaces() = DesktopStartupTiming.measure("startWorkspaceNotifications") {
        val harness = workspaces
        harness.deliverQueuedAnswers()
        DesktopStartupTiming.measure("wake") { harness.wake() }
        page.onAgentActivity(activity(5))
    }
    init {
        com.mindtravel.reduction.core.settings.WorkflowPolicy.useConfig(configDir)
        com.mindtravel.reduction.core.settings.PromptSources.configure(configDir)
    }
    private val main = Executors.newSingleThreadExecutor { Thread(it, "reduction-main").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher())

    private val page = PageLink()
    private val diagnosticLog = com.mindtravel.reduction.diagnostics.DiagnosticLog.configure(File(data, "diagnostics"),
        build = javaClass.getResourceAsStream("/reduction-source-version.txt")?.bufferedReader()?.use { it.readText().trim() } ?: "unknown",
        recoveryExecutor = java.util.concurrent.Executor { task ->
            Thread({ DesktopStartupTiming.measure("diagnosticHistory") { task.run() } },"desktop-diagnostic-history").apply {
                isDaemon=true; priority=Thread.MIN_PRIORITY; start()
            }
        }, warning = { warning -> page.onError("diagnostic-storage", warning.optString("message", "诊断日志空间不足或保存失败，请迁移日志目录；已有记录不会自动删除。")) })
    private val assistantAuthorization = "Bearer " + java.util.UUID.randomUUID().toString()
    init {
        com.mindtravel.reduction.desktop.integrations.writePrivateText(
            File(configDir,"assistant-$port.header").toPath(),"Authorization: $assistantAuthorization\n")
        java.nio.file.Files.deleteIfExists(File(configDir, "secretary-$port.header").toPath())
    }
    private val toolPlugins = ToolPlugins(configDir).also {
        com.mindtravel.reduction.core.settings.ModelPlugins.usePackages(it.packages)
    }
    private val personalStore = data.let { directory ->
        com.mindtravel.reduction.core.card.openPersonalLibrary(directory) { JdbcLedger(File(directory, "personal.sqlite3")) }
    }
    private val librarySettings = com.mindtravel.reduction.core.settings.LibrarySettings(personalStore)
    private val settings = DesktopSettings(configDir, librarySettings)
    private val settingsEditLock = Any()
    init { toolPlugins.bindLibrary(librarySettings) }
    private val cards = CardRepository(personalStore, File(data, ".cards-render"))
    private val cardVersions = CardVersionStore(data,personalStore)
    init { com.mindtravel.reduction.feature.chat.data.WorkflowPromptCards.bind(cards) }
    /** The author's private log on this machine: exchanges, audio and app actions, by exchange id. */
    private val personalLog = PersonalLog(File(data, "personal-log"))
    /** To-dos, kept as the phone keeps them; a computer has no alarms, so the review card is the reminder. */
    private val memos = MemoStore(personalStore)
    /** REDUCTION_API_BASE points the models somewhere else, which is how this is tested without spending anything. */
    private val models = ModelGraph(System.getenv("REDUCTION_API_BASE")?.takeIf { it.isNotBlank() }?.let {
        DeepSeekHttp(baseUrl = it, log = com.mindtravel.reduction.core.Logs::add)
    } ?: DeepSeekHttp(log = com.mindtravel.reduction.core.Logs::add))
    private val dotHttp by lazy { DotResponsesHttp() }
    private val dotShell by lazy { DotResponsesShell() }
    private fun sendToDot(body: ByteArray, cancellation: com.mindtravel.reduction.core.CancelSignal,
                          timeoutSeconds: Long = 180, onDelta: ((String) -> Unit)? = null,
                          diagnostic: com.mindtravel.reduction.diagnostics.DiagnosticContext? = null): com.mindtravel.reduction.model.chat.ModelTransportResponse {
        val endpoint = System.getenv("REDUCTION_DOT_RESPONSES_URL")?.takeIf { it.isNotBlank() }
            ?: "http://127.0.0.1:8788/v1/responses".takeIf { DesktopRuntime.windows }
        return if (endpoint != null) dotHttp.post(endpoint, body, cancellation, java.time.Duration.ofSeconds(timeoutSeconds), onDelta, diagnostic)
        else dotShell.post(body, cancellation, timeoutSeconds, onDelta, diagnostic)
    }
    private val codex by lazy { NativeCodexResponses() }
    private fun modelGateway(dotStreamTimeoutSeconds: Long = 180) = com.mindtravel.reduction.model.chat.DiagnosticChatGateway(
        com.mindtravel.reduction.model.chat.RoutingChatGateway.builtIn(
            models.chatGateway, sendToCodex = { body, signal, diagnostic -> codex.post(body, signal, diagnostic) },
            streamDot = { body, signal, diagnostic, delta -> sendToDot(body, signal, dotStreamTimeoutSeconds, delta, diagnostic) },
            sendToDot = { body, signal, diagnostic -> sendToDot(body,signal,diagnostic=diagnostic) }
        )
    )
    private val routingGateway = modelGateway()
    private val cardSessions = CardModelSessionFactory { cfg ->
        routingGateway.openModelSession(ChatRequest(
            apiKey = cfg.assistantApi?.key.orEmpty(), model = cfg.assistantModel, messages = emptyList(), tools = emptyList(),
            modelPlugin = cfg.assistantProfile, apiBase = cfg.assistantApi?.baseUrl.orEmpty(),
            pluginOptions = cfg.assistantApi?.pluginOptions ?: ModelPluginOptions()))
    }
    // The relay keeps a background turn alive through upstream recovery and sends SSE
    // keepalives. Give workspace work a bounded budget that can outlast that recovery.
    private val workspaceGateway = modelGateway(dotStreamTimeoutSeconds = 600)
    private val ttsCache = TtsCache(File(data, "tts_cache"))
    private val synthesizer = TtsSynthesizer(models.audioGateway, ttsCache)
    private val onMain: (() -> Unit) -> Unit = { block -> scope.launch { block() } }

    /** The machine's own loudspeakers and microphone; null when they cannot be reached, and the page stands in. */
    private val audio = SystemAudio.find()
    private val microphones = if (DesktopRuntime.windows) WindowsMicrophones(File(configDir, "microphone-input")) else null
    private val captures = CaptureCoordinator(audio?.let { microphone ->
        { microphone.openCapture(microphones?.captureInput()) }
    }, ::acceptCapture)
    val usesSystemAudio: Boolean get() = audio != null
    private val pageSpeech = PageSpeech(page, onMain)
    private val speech = SpeechController(
        settings, ReplyStreamer(synthesizer, audio?.Speech(onMain) ?: pageSpeech, scope), ttsCache, page
    )
    private val cues = SpokenCues(
        settingsRepository = settings,
        synthesizer = synthesizer,
        bundled = mapOf(
            Cue.OK to bundled("ack_done.wav"), Cue.RETRYING to bundled("cue_retrying.wav"),
            Cue.NO_NETWORK to bundled("cue_no_network.wav"), Cue.FAILED to bundled("cue_failed.wav"),
            Cue.NOT_HEARD to bundled("cue_not_heard.wav")
        ),
        sampleRate = SAMPLE_RATE,
        scope = scope
    )
    private fun activity(limit: Int): String = workspacesOwner.currentOrNull()?.activity(limit)
        ?: AgentActivity.json(emptyList(), finishedLimit = limit)
    private val publicCardPrivacy = desktopPublicPrivacy(toolPlugins::publicCardPrivacy, toolPlugins.packages)
    private val integrationConfig = IntegrationConfig(File(configDir,"integrations.json"))
    /** Sets cards as articles: for the assistant's tool, and for the page's preview, which asks for the template in use. */
    private val articles = ArticleBuilder(
        asset = { resourceText(it) },
        assetBytes = { path -> javaClass.classLoader.getResourceAsStream(path)!!.use { it.readBytes() } },
        card = { cards.read(it) },
        privacy = publicCardPrivacy
    )
    private val cardSources = CardSources(File(configDir, "card-sources.json"))
    private val openCodeHarness = OpenCodeHarness(data, settings::load, { toolPlugins.permits("opencode") }, listOf(data, configDir))
    private val cardFiles = CardFiles(cards, File(data, "exports"), publicCardPrivacy)
    private val pdfTranslation = PdfTranslation(cardSessions, settings::load)
    private val historyRepository = HistoryRepository(personalStore, File(data, "chat_history.json.context"))
    private val taskHarnessSettings = TaskHarnessSettings(configDir)
    private val workspacesOwner = TaskHarnessOwner { kind ->
        DesktopStartupTiming.measure("createSelectedHarness") {
            when (kind) {
                TaskHarnessKind.SUPER_AGENT -> createSuperAgentHarness()
                TaskHarnessKind.LEGACY -> createLegacyHarness()
            }
        }
    }

    private fun receiveTaskAnswer(message: String, note: String, deliveryId: String, session: String): Boolean =
        conversation.submit(message, note, emptyList(), trace = session, deliveryId = deliveryId, privateRouting = true)

    private fun createLegacyHarness(): TaskHarness {
        val activity = DesktopLegacyActivity(data, ::resourceText)
        val root = File(data, "workspace-chiefs")
        val orders = WorkOrders(File(root, "work-orders.sqlite3"))
        val materials = PersonalMaterials(File(root, "materials"), com.mindtravel.reduction.chief.SelectedPersonalCards(personalStore),
            personalLog, File(data, "turn-replay"), memos, cards::cardWriteScope)
        val workspaceCards = WorkspaceCardTools(File(root, "card-libraries"), cardSources, publicCardPrivacy)
        val chief = ChiefOffice(root, settings::load, workspaceGateway, orders, materials,
            LegacyOrderEvidence(activity.agentRuns, activity.agentWorkflow), models.searchGateway, cardSources, toolPlugins, listOf(data, configDir),
            { backend -> StaffDirectory(backend, activity.agentRuns, activity.agentWorkflow, orders) { settings.load().agentDirectories } },
            { cfg, project, workspace, liveLibrary ->
                if (liveLibrary) CardTool(cards, cardFiles, cfg, cardSources, libraryRoot = workspace)
                else workspaceCards.forWorkspace(cfg, project, workspace)
            }, cardReadTools = { check -> com.mindtravel.reduction.feature.chat.model.tools.CardReadTools(cards, check).tools() },
            updateWorkspaceAccess = ::updateWorkspaceAccess, chatAttachments = WorkspaceChatAttachments(personalStore),
        ) { integrationConfig.get(IntegrationConfig.ALPHAXIV_KEY) }
        return LegacyHarness(settings::load, activity, orders, chief, personalStore, cards, cardFiles,
            { phoneAssistant.activeSource() }, ::receiveTaskAnswer) { conversation.acceptChiefNotification(it) }
    }

    private fun createSuperAgentHarness(): TaskHarness =
        SuperAgentHarness(
            File(data, "native-runtime/assistant-questions.sqlite3"),
            projects = { settings.load().agentDirectories.map { it.projectId }.filter(String::isNotBlank) },
            activePhone = { phoneAssistant.activeSource() },
            receiveAnswer = ::receiveTaskAnswer,
        ) {
            DesktopSuperAgent(data, configDir, settings::load, settingsEditLock, personalStore, cards, publicCardPrivacy,
                workspaceGateway, cardSources, diagnosticLog, { conversation }, { historyRepository },
                object : DesktopPeerAuthority {
                    override fun current(): String? = phoneAssistant.activeSource()
                    override fun <T> withCurrent(action: (String?) -> T): T = phoneAssistant.withCurrentPeer(action)
                }, { Logs.add(it) })
        }
    internal val workspaces: TaskHarness get() = workspacesOwner.currentOrNull() ?: workspacesOwner.start(taskHarnessSettings::load)

    private fun taskHarnessSettings(args: JSONObject): JSONObject {
        if (args.length() > 0) {
            require(args.keySet() == setOf("kind"))
            val kind = TaskHarnessKind.parse(args.getString("kind"))
            val harness = workspacesOwner.select(kind, restart = true) { taskHarnessSettings.save(kind) }
            chat.cancelUnauthorized()
            harness.deliverQueuedAnswers()
            harness.wake()
            page.onAgentActivity(activity(5))
        }
        return JSONObject().put("kind", taskHarnessSettings.load().wire)
            .put("active", workspacesOwner.activeKind()?.wire ?: JSONObject.NULL)
    }
    internal fun closeWorkspaces() {
        workspaceStartup.close()
        workspacesOwner.close()
    }
    /** Optional external interfaces; each has its own tool and its own card. */
    private val integrations = Integrations(cards, integrationConfig)
    private fun assistantToolBinding(exposure: AssistantToolExposure): AssistantToolBinding =
        toolPlugins.assistantTools(exposure)

    private fun currentPhoneSource() = phoneAssistant.activeSource()

    private val phoneAssistant: PhoneAssistantEndpoint = PhoneAssistantEndpoint(configDir, settings::load,
        { workspaces.scope(it) }, libraryIdentity = { sync.desktopControlIdentity() },
        sourceLibraryId = { personalStore.libraryId.value },
        pendingNotifications = { workspaces.pending(it) },
        acknowledgeNotification = { source, id, receipt -> workspaces.acknowledge(source, id, receipt) },
        queryCodex = { body, signal, diagnostic -> codex.post(body, signal, diagnostic) },
        queryDot = { body, signal, diagnostic -> sendToDot(body, signal, timeoutSeconds = 45, diagnostic = diagnostic) },
        streamDot = { body, signal, diagnostic, delta -> sendToDot(body, signal, onDelta = delta, diagnostic = diagnostic) },
        apiGateway = routingGateway, packages = toolPlugins.packages,
        assistantTools = { assistantToolBinding(AssistantToolExposure.PAIRED_PHONE) }, taskView = ::phoneTask,
        harnessActivation = { workspaces; workspacesOwner.activation() },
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
    private val chat = ChatController(
        useNativeWorkspaces = { (workspacesOwner.activeKind() ?: taskHarnessSettings.load()) == TaskHarnessKind.SUPER_AGENT },
        settingsRepository = settings,
        consultation = { _, project, question -> workspaces.read(project, question) },
        onChiefQuestion = { _, project, expectedScope, turn, prompt, request ->
            val harness = workspaces
            require(harness.scope(project) == expectedScope) { "工作区绑定或任务 Harness 已变化" }
            pendingQuestion = SpokenQuestion(prompt, emptyList(), harness.ask(project, turn, prompt, emptyList(), request))
        },
        capabilities = { _, turn, _, origin, signal ->
            signal.ensureActive()
            val harness = workspaces
            val access = AssistantWorkspaceAccess.resolve(settings.load(), harness::scope)
            val source = origin?.messageId?.takeIf { it.startsWith("answer-") }?.removePrefix("answer-")
                ?.let(harness::answerSource) ?: SuperAgentConversationDelivery.DESKTOP
            val native = harness.bindAssistant(origin, turn, access, source)
            com.mindtravel.reduction.feature.chat.ui.AssistantTurnCapabilities(
                extensions = assistantToolBinding(AssistantToolExposure.LOCAL).tools +
                    if (toolPlugins.permits("opencode")) openCodeHarness.tools().map(toolPlugins::guard) else emptyList(),
                recordQuestion = { prompt, request ->
                    if (pendingQuestion == null) recordSpokenQuestion("", turn, prompt, emptyList(), request)
                },
                workspaceTools = native.tools, completeWorkspaceReply = native.completeReply
            )
        },
        chatEngine = ChatSession(routingGateway),
        speech = speech,
        say = { cue -> audio?.play(cues.sound(cue)) ?: pageSpeech.play(0, cues.sound(cue)) },
        emitter = page,
        scope = scope
    )
    private val conversation: Conversation = Conversation(
        settingsRepository = settings,
        history = historyRepository,
        cards = cards,
        chat = chat,
        emitter = page,
        today = { LocalDate.now().toString() },
        place = "电脑",
        diagnosticUiSubscribed = page::hasSubscribers,
        diagnosticNotificationSource = { ChiefNotificationTarget.DESKTOP },
        summarizeDelivery = { request, reply, diagnostic -> com.mindtravel.reduction.feature.chat.model.summarizeChiefReply(routingGateway, settings.load(), request, reply, diagnostic) },
        journal = personalLog,
        taskAnswerAuthorization = { version ->
            val owner = workspacesOwner
            val harness = workspaces
            val checkAnswer = harness.answerAuthorization(version)
            val authorized = { owner.isCurrent(harness) && checkAnswer() }
            authorized
        }
    )

    private val annotationReaders = java.util.concurrent.Semaphore(4)
    private val annotations = PenAnnotations(
        access = toolPlugins::annotationAccess,
        instructions = toolPlugins::annotationInstructions,
        launch = { action -> scope.launch(Dispatchers.IO) { action() } },
        transcribe = { audio ->
            val key = settings.load().apiKey
            check(key.isNotBlank()) { "语音录入需要配置语音 API Key" }
            val heard = models.audioGateway.transcribe(key, audio)
            (EndWords.strip(heard) ?: heard).trim()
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
        }
    )

    private fun annotationReplyStored(trace: String, answer: String?) {
        annotations.finished(trace, answer != null, answer ?: "本轮答复未能保存至对话")
    }

    /** What this computer shares with the user's phone; the phone comes to it. */
    private val installedSkins = javaClass.classLoader.getResourceAsStream("skin-catalog.json")
        ?.use(com.mindtravel.reduction.core.settings.InstalledSkins::read)
    private val appearance = com.mindtravel.reduction.core.settings.LibraryAppearance(personalStore).apply {
        onChange = {
            val snapshot = export()
            currentPetSkin = installedSkins?.resolve(snapshot.optJSONObject("skin")?.optString("value"))
            page.onAppearanceChanged(snapshot.toString())
        }
    }
    @Volatile private var currentPetSkin = installedSkins?.resolve(personalStore.preferences().skin)
    private val sync = SealedPersonalExchange(personalStore)

    // ── the pet: the small figure on the desktop that stands for all this ────
    @Volatile private var petSpeaking = false
    private val petListening get() = captures.isRecording(CaptureOwner.Pet)
    @Volatile private var petLine = ""
    @Volatile private var petLineId = 0L

    private data class SpokenQuestion(val prompt:String,val choices:List<String>,val reference:JSONObject)
    @Volatile private var pendingQuestion: SpokenQuestion? = null
    @Volatile private var petQuestion: JSONObject? = null
    private fun recordSpokenQuestion(project:String,turn:String,prompt:String,choices:List<String>,subjectContext:String=""){
        pendingQuestion=SpokenQuestion(prompt,choices,workspaces.ask(project,turn,prompt,choices,subjectContext))
    }
    private var petChoices = emptyList<String>()
    @Volatile private var petKind = "say"
    @Volatile private var petReview: Pair<String, String>? = null

    /** [kind] is "say" for something to read, "dictation" for text the pet is to put on the clipboard. */
    @Synchronized private fun petSays(line: String, kind: String = "say", choices: List<String> = emptyList()) {
        if(kind!="question")petQuestion=null
        petChoices = choices
        petLine = line.trim()
        petKind = kind
        petLineId++
    }

    /** What the pet should look like now, and the last thing worth a speech bubble. */
    @Synchronized private fun petState(): String {
        val skin = currentPetSkin
        return JSONObject().put("choices", JSONArray(petChoices))
        .put("state", when {
            petListening -> "listening"
            petSpeaking -> "speaking"
            chat.isBusy() -> "thinking"
            else -> "idle"
        })
        .put("line", petLine).put("lineId", petLineId).put("kind", petKind).put("skin", skin)
        .apply {
            installedSkins?.petAppearance(skin)?.let { palette ->
                fun color(value: Int) = String.format(java.util.Locale.ROOT, "#%06X", value and 0xffffff)
                put("replyTheme", JSONObject().put("surface", color(palette.surface))
                    .put("ink", color(palette.ink)).put("border", color(palette.border)))
            }
            petQuestion?.let { put("questionRef",it) }
            petReview?.let { (id, name) -> put("reviewId", id).put("reviewCard", name) }
        }
        .put("ready", settings.load().apiKey.isNotBlank())
        .toString()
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
            val cfg = settings.load()
            VoiceTrace.mark(id, "asrstart")
            val heard = runCatching { models.audioGateway.transcribe(cfg.apiKey, bytes) }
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
                dictate -> {
                    petSays("整理中…")
                    val written = runCatching { tidy(cfg, text, submission.diagnostic) }
                    petSays(written.getOrNull()?.takeIf { it.isNotBlank() } ?: text, kind = "dictation")
                }
                else -> {
                    if (pet) petSays("“$text”")
                    // Page delivery uses its composer snapshot, including pending attachments.
                    // The same submission ID crosses into the persisted conversation for deduplication.
                    if (pet) conversation.submitVoice(id, text, "[]")
                    else page.onCaptureText(submission.captureId,id,text)
                }
            }
        }
    }

    /**
     * Dictation: what was said, as one would have written it. It is not part of the conversation — no
     * history, no cards, no tools — and nothing in it is answered.
     */
    private fun tidy(settings: AppSettings, spoken: String, diagnostic: com.mindtravel.reduction.diagnostics.DiagnosticContext? = null): String {
        require(!settings.missingAssistantApi) { "请先配置助手的对话模型" }
        val written = StringBuilder()
        val api = settings.assistantApi
        val messages = listOf(ChatMessage(Role.SYSTEM, DICTATION), ChatMessage(Role.USER, spoken))
        routingGateway.stream(
            ChatRequest(
                apiKey = api?.key.orEmpty(),
                model = settings.assistantModel,
                messages = messages,
                tools = emptyList(),
                temperature = 0.2,
                modelPlugin = settings.assistantProfile,
                apiBase = api?.baseUrl.orEmpty(),
                pluginOptions = api?.pluginOptions ?: com.mindtravel.reduction.model.chat.ModelPluginOptions(),
                diagnostic = diagnostic,
                diagnosticSources = com.mindtravel.reduction.model.chat.DiagnosticMaterials.snapshot(messages,
                    "dictation_assembly", diagnostic?.traceId ?: "dictation")
            )
        ) { event ->
            when (event) {
                is ChatStreamEvent.Content -> written.append(event.text)
                is ChatStreamEvent.Failure -> throw IllegalStateException(event.message)
                else -> Unit
            }
        }
        return written.toString().trim().replace(Regex("\\s*\\n+\\s*"), " ")
    }

    private val approvals = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private val approvalIds = AtomicLong()

    init {
        page.historyReader = conversation::historyJson
        AgentActivity.onChange = { page.onAgentActivity(activity(5)) }
        // The review card for to-dos, written from the store as the phone writes it.
        val writeMemos = { cards.writeProgramCard(MemoCard.CARD, com.mindtravel.reduction.feature.chat.data.CardDocument.from(MemoCard.render(memos)), MemoCard.PURPOSE) }
        memos.onChange = {
            writeMemos()
            page.onMemosChanged()
        }
        writeMemos()
        integrations.writeCards()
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
                is NativeEvent.TtsStart -> petSpeaking = true
                is NativeEvent.TtsDone, is NativeEvent.TtsStopped, is NativeEvent.TtsError -> petSpeaking = false
                is NativeEvent.ChatAborted -> { pendingQuestion = null; petSpeaking = false }
                is NativeEvent.ChatDone -> {
                    val question = pendingQuestion
                    pendingQuestion = null
                    if (question == null) petSays(event.full)
                    else synchronized(this) { petQuestion=question.reference;petSays(question.prompt,"question",question.choices) }
                }
                is NativeEvent.ChatError -> {
                    pendingQuestion = null
                    petSpeaking = false
                    petSays(event.message)
                }
                is NativeEvent.ToolStarted -> petSays(event.summary + "…")
                else -> Unit
            }
        }
        startWorkspaceNotifications()
        cues.prepare()
    }

    private fun startWorkspaceNotifications() {
        conversation.onChiefDeliveryReady = {
            workspacesOwner.currentOrNull()?.wake()
        }
        conversation.onChiefDelivery = { id, text ->
            if (!petListening) {
                if (petQuestion == null) petSays(text)
                speech.autoReadIfIdle(id, text, conversation.diagnosticContextForMessage(id))
            }
        }
    }

    override fun requestToolApproval(title: String, message: String, callback: (Boolean) -> Unit) {
        val id = approvalIds.incrementAndGet().toString()
        approvals[id] = callback
        page.askApproval(id, title, message)
    }

    // ── the web server ──────────────────────────────────────────────────────


    private fun saveSettings(raw: () -> String): String = com.mindtravel.reduction.core.settings.SettingsSaveReceipt.capture { synchronized(settingsEditLock) {
            val current = settings.loadForEdit()
            val edit = com.mindtravel.reduction.core.settings.SettingsEdit.read(raw())
            val proposed = edit.resolve(current)
            persistSettings(current, proposed, edit.context)
        } }

    private fun modelSettingsConflict(raw: () -> String): String =
        synchronized(settingsEditLock) { settings.modelSettingsConflict(raw()) }

    private val httpResources by lazy {
        DesktopHttpResources(conversation, cards, cardFiles, javaClass.classLoader)
    }
    private val nativeBridge by lazy {
        DesktopBridge(
            settings = settings, toolPlugins = toolPlugins, appearance = appearance,
            conversation = conversation, scope = scope, cardFiles = cardFiles,
            pdfTranslation = pdfTranslation, routingGateway = routingGateway, page = page,
            cardSources = cardSources, activity = ::activity, activityDetail = { target -> workspaces.activityDetail(target) },
            personalLog = personalLog, cards = cards, articles = articles, speech = speech,
            nativeAudio = { audio != null }, memos = memos, saveSettings = ::saveSettings,
            modelSettingsConflict = ::modelSettingsConflict, resourceText = ::resourceText
        )
    }
    private val http by lazy {
        DesktopHttpRoutes(
            port = port, windowsAccountProvider = { windowsAccount }, sync = sync, page = page,
            petState = ::petState, resources = httpResources, assistantAuthorization = assistantAuthorization,
            annotationReaders = annotationReaders, annotations = annotations, diagnosticLog = diagnosticLog,
            conversation = conversation, toolPlugins = toolPlugins, activeHarness = { workspaces }, microphones = microphones,
            captures = captures, settings = settings, speech = speech, codexProvider = { codex },
            routingGateway = routingGateway, cardSources = cardSources, openCodeHarness = openCodeHarness,
            integrationConfig = integrationConfig, phoneAssistant = phoneAssistant, chat = chat,
            cards = cards, cardFiles = cardFiles, personalStore = personalStore,
            workspaceTask = { action, args -> workspaceTask(action, args, pairedPhone = false)?.toString() },
            bridge = nativeBridge, memos = memos, appearance = appearance, pageSpeech = pageSpeech,
            approvals = approvals, firstPaint = workspaceStartup::pageReady, taskHarnessSettings = ::taskHarnessSettings
        )
    }

    fun handle(exchange: HttpExchange) = http.handle(exchange)

    private fun persistSettings(current: AppSettings, proposed: AppSettings, context: JSONObject? = null,
                                beforeCommit: (AppSettings, AppSettings) -> Unit = { _, _ -> }): String {
        var committed: String? = null
        fun save() {
            committed = settings.save(proposed, current, context, beforeCommit)
        }
        val harness = workspacesOwner.currentOrNull()
        openCodeHarness.updatePermissions(current, proposed) {
            if (harness == null) save() else harness.updatePermissions(current, proposed, ::save)
        }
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
            require(DesktopRuntime.localPath(binding.path).canonicalFile == DesktopRuntime.localPath(expectedRoot).canonicalFile) {
                "工作区目录已变化，请重新读取当前绑定"
            }
            if (binding.writable == writable && binding.hasWriteFlag) return
            val proposed = current.copy(agentDirectories = current.agentDirectories.map {
                if (it.projectId == project) it.copy(writable = writable, hasWriteFlag = true) else it
            })
            persistSettings(current, proposed)
        }
    }

    private fun resourceText(name: String): String =
        javaClass.classLoader.getResourceAsStream(name)!!.use { String(it.readBytes(), Charsets.UTF_8) }

    private fun bundled(name: String): ByteArray =
        WavPcm.parse(javaClass.classLoader.getResourceAsStream(name)!!.use { it.readBytes() }).data

    private companion object {
        const val SAMPLE_RATE = 24_000

        /** What the model is asked to do with a dictation. */
        val DICTATION get() = com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/dictation").body

    }
}
