package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.card.CardExportRoutes

import com.mindtravel.reduction.core.journal.JdbcLedger

import com.mindtravel.reduction.core.events.NativeEvent
import com.mindtravel.reduction.feature.chat.ui.acceptChiefNotification
import kotlinx.coroutines.channels.Channel

import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.core.events.EventSink
import com.mindtravel.reduction.core.host.ToolApprovalHost
import com.mindtravel.reduction.core.journal.PersonalLog
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.desktop.integrations.IntegrationConfig
import com.mindtravel.reduction.desktop.integrations.Integrations
import com.mindtravel.reduction.core.settings.SettingsGateway
import com.mindtravel.reduction.feature.chat.data.CardDocument
import com.mindtravel.reduction.feature.chat.data.attachFile
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.feature.chat.data.HistoryRepository
import com.mindtravel.reduction.feature.article.ArticleBuilder
import com.mindtravel.reduction.feature.memo.MemoCard
import com.mindtravel.reduction.feature.memo.MemoView
import com.mindtravel.reduction.feature.memo.data.MemoStore
import com.mindtravel.reduction.personal.SealedPersonalExchange
import com.mindtravel.reduction.feature.chat.model.ChatSession
import com.mindtravel.reduction.feature.chat.model.tools.ActivityTarget
import com.mindtravel.reduction.feature.chat.model.tools.AgentActivity
import com.mindtravel.reduction.feature.chat.model.tools.AgentRuns
import com.mindtravel.reduction.feature.chat.model.tools.AgentWorkflow
import com.mindtravel.reduction.feature.chat.model.tools.AgentRunMonitor
import com.mindtravel.reduction.core.tool.SshStaffExecutor
import com.mindtravel.reduction.feature.chat.model.tools.DelegateTaskTool
import com.mindtravel.reduction.feature.chat.ui.ChatController
import com.mindtravel.reduction.feature.chat.ui.Conversation
import com.mindtravel.reduction.feature.voice.Cue
import com.mindtravel.reduction.feature.voice.EndWords
import com.mindtravel.reduction.feature.voice.ReplyStreamer
import com.mindtravel.reduction.feature.voice.SpeechController
import com.mindtravel.reduction.feature.voice.SpokenCues
import com.mindtravel.reduction.hardware.audio.SpeechOutput
import com.mindtravel.reduction.hardware.audio.WavPcm
import com.mindtravel.reduction.hardware.pc.PcGateway
import com.mindtravel.reduction.hardware.pc.PcInfo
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
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import com.mindtravel.reduction.core.VoiceTrace
import java.util.concurrent.atomic.AtomicLong
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken

private class UnknownBridgeMethod : Exception()

/** The native bridge contract transports strings, booleans and signed 32-bit integers. */
private fun bridgeArguments(body: ByteArray): JSONArray =
    JsonReader(java.io.InputStreamReader(body.inputStream(), Charsets.UTF_8.newDecoder())).use { reader ->
        reader.beginArray()
        val args = JSONArray()
        while (reader.hasNext()) {
            when (reader.peek()) {
                JsonToken.STRING -> args.put(reader.nextString())
                JsonToken.BOOLEAN -> args.put(reader.nextBoolean())
                JsonToken.NUMBER -> args.put(reader.nextInt())
                else -> throw IllegalArgumentException("Invalid bridge argument")
            }
        }
        reader.endArray()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        args
    }

/**
 * Reduction on a computer. The conversation — history, prompt, tools, cards, staff,
 * speech — is the very code the phone runs; this file is only its host: a small web
 * server on this machine alone, and a browser page as the screen, the speaker and the
 * microphone.
 *
 *   page ──POST /bridge/<method>──▶ the calls the phone's page makes to its app
 *   page ◀──GET /events (stream)── the events the app sends its page, and speech as PCM
 */
internal fun prepareDesktopSockets() {
    // The Windows JDK uses a Unix-domain socket when it creates an HTTP selector.
    if (DesktopRuntime.windows &&
        System.getProperty("jdk.net.unixdomain.tmpdir") == null) {
        val profile = System.getenv("USERPROFILE") ?: System.getProperty("user.home")
        val socketDir = java.nio.file.Files.createDirectories(File(profile, ".rd-sock").toPath())
        System.setProperty("jdk.net.unixdomain.tmpdir", socketDir.toString())
    }
}

fun main(args: Array<String>) {
    prepareDesktopSockets()
    WindowsPackage.checkStartup()
    val port = args.firstOrNull()?.toIntOrNull() ?: 8780
    val data = DesktopRuntime.dataDir
    val locations = listOf(data, DesktopRuntime.configDir, DesktopRuntime.root.canonicalFile).map(File::toPath)
    require(locations.indices.all { i -> locations.indices.all { j -> i == j || !locations[i].startsWith(locations[j]) } }) {
        "程序资源、配置和用户数据需要使用独立目录"
    }
    check(data.isDirectory || data.mkdirs()) { "无法打开个人数据目录：$data" }
    VoiceTrace.directory = data

    val server = try {
        HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    } catch (e: java.net.BindException) {
        System.err.println("端口 $port 已被占用。换一个端口启动，比如：./scripts/start-wsl.sh ${port + 1}")
        return
    }
    val desktop = Desktop(data, DesktopRuntime.configDir, port)
    server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    server.createContext("/") { exchange ->
        runCatching { desktop.handle(exchange) }.onFailure {
            // Said in the log: a request that fails without a word leaves nothing to go on.
            System.err.println("${exchange.requestMethod} ${exchange.requestURI} failed: $it")
            exchange.close()
        }
    }
    server.start()
    desktop.resumePendingTaskAnswers()
    println("Reduction 已启动：http://localhost:$port")
    println(if (desktop.usesSystemAudio) "声音和麦克风：这台电脑自己的设备" else "声音和麦克风：没找到系统音频工具，由打开页面的浏览器代劳（运行 platform/windows/install.sh 可装上）")
    println("数据在 ${data.path}，设置在 ${desktop.configDir.path}")
    Thread.currentThread().join()
}

class LocalShell : PcGateway {
    override fun exec(profile: PcProfile, command: String): String = run(command, null)
    override fun send(profile: PcProfile, command: String, input: ByteArray): String = run(command, input)

    override fun send(profile:PcProfile, command:String, input:ByteArray, cancellation:com.mindtravel.reduction.core.CancelSignal):String = run(command,input,cancellation)

    internal fun run(command: String, input: ByteArray?, cancellation:com.mindtravel.reduction.core.CancelSignal?=null,
                     onLine: ((String) -> Unit)? = null): String {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val subscription=cancellation?.onCancel { process.descendants().use { children -> children.forEach { it.destroyForcibly() } }; process.destroyForcibly() }
        try {
            cancellation?.ensureActive()
            process.outputStream.use { if (input != null) it.write(input) }
            val output = process.inputStream.bufferedReader().use { reader ->
                if (onLine == null) reader.readText() else { reader.forEachLine(onLine); "" }
            }
            process.waitFor()
            return output
        } finally {
            subscription?.close()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    override fun connect(profile: PcProfile) = Unit
    override fun isConnected() = true
    override fun info(profile: PcProfile): PcInfo = throw UnsupportedOperationException()
    override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit) = AutoCloseable { }
    override fun publicKey() = ""
    override fun close() = Unit
}

/** Everything the page is told, sent to every open page as a stream of JSON lines. */
class PageLink : EventSink {
    fun hasSubscribers(): Boolean = pages.isNotEmpty()
    private val pages = CopyOnWriteArrayList<OutputStream>()

    /** Told of every event as well: there is more to the application than its page. */
    @Volatile
    var onEvent: (NativeEvent) -> Unit = {}

    override fun emit(event: NativeEvent) {
        runCatching { onEvent(event) }
        send(JSONObject().put("fn", event.wire).put("args", JSONArray(event.arguments.toList())))
    }

    /** Something for the page's own machinery rather than for the app's page code. */
    fun audio(session: Long, pcm: ByteArray, playbackGeneration: String? = null) =
        send(JSONObject().put("signal","audio").put("session",session).put("pcm",Base64.getEncoder().encodeToString(pcm)).putOpt("playbackGeneration", playbackGeneration))
    fun audioEnd(session: Long, playbackGeneration: String? = null) = send(JSONObject().put("signal","audioEnd").put("session",session).putOpt("playbackGeneration", playbackGeneration))
    fun audioStop(session: Long, playbackGeneration: String) = send(JSONObject().put("signal","audioStop").put("session", session).put("playbackGeneration", playbackGeneration))
    fun gazeSelection(binding: Pair<String,String>) = send(JSONObject().put("signal","gazeSelection")
        .put("id",binding.first).put("epoch",binding.second))
    fun askApproval(id: String, title: String, message: String) =
        send(JSONObject().put("signal","approval").put("id",id).put("title",title).put("message",message))

    private fun send(message: JSONObject) {
        val line = "data: $message\n\n".toByteArray(Charsets.UTF_8)
        for (page in pages) {
            try {
                synchronized(page) {
                    page.write(line)
                    page.flush()
                }
            } catch (t: Throwable) {
                pages.remove(page)
            }
        }
    }

    /** Keeps [exchange] open as a page's event stream until the page goes away. */
    fun serve(exchange: HttpExchange) {
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.responseBody
        pages += out
        com.mindtravel.reduction.diagnostics.DiagnosticLog.current?.status()?.optJSONArray("warnings")?.let { warnings ->
            for (index in 0 until warnings.length()) onError("diagnostic-storage",warnings.getJSONObject(index).getString("message"))
        }
        try {
            while (out in pages) {
                Thread.sleep(15_000)
                synchronized(out) {
                    out.write(": still here\n\n".toByteArray())
                    out.flush()
                }
            }
        } catch (t: Throwable) {
            pages.remove(out)
        }
    }
}

/** Speech goes to the page as PCM; the page plays it and says when it has finished. */
class PageSpeech(private val page: PageLink, private val onMain: (() -> Unit) -> Unit) : SpeechOutput,
    com.mindtravel.reduction.feature.voice.SpeechPlaybackFacts {
    private val sessions = AtomicLong()
    private val ending = ConcurrentHashMap<Long, () -> Unit>()
    private val playbackObservers = ConcurrentHashMap<Long, (com.mindtravel.reduction.feature.voice.SpeechPlaybackFact) -> Unit>()
    private val playbackSourceCounts = ConcurrentHashMap<Long, Int>()
    val playbackGeneration: String = java.util.UUID.randomUUID().toString()
    private val playbackReceipts = ConcurrentHashMap<Long, String>()

    override fun observePlayback(token: Long, observer: (com.mindtravel.reduction.feature.voice.SpeechPlaybackFact) -> Unit) {
        if (token > 0 && token <= sessions.get()) playbackObservers[token] = observer
    }

    @Synchronized fun observed(value: JSONObject): Boolean {
        if (value.getString("playbackGeneration") != playbackGeneration) return false
        val session = value.getLong("session")
        val kind = value.getString("kind")
        require(kind in setOf("completed", "stopped", "failed"))
        val sources = value.getInt("sourceCount")
        val ended = value.getInt("endedCount")
        require(sources >= 0 && ended >= 0 && ended <= sources)
        val basis = value.getString("observation")
        require(basis in setOf("audio_buffer_source_onended", "empty_audio_queue"))
        require(kind == "failed" || sources == ended)
        require(basis != "empty_audio_queue" || sources == 0)
        val signature = "$kind/$sources/$ended/$basis"
        playbackReceipts[session]?.let { return it == signature }
        val observer = playbackObservers[session] ?: return false
        val sent = playbackSourceCounts[session] ?: return false
        require(if (kind == "failed") sources <= sent else sources == sent)
        if (!playbackObservers.remove(session, observer)) return false
        playbackSourceCounts.remove(session)
        playbackReceipts[session] = signature
        observer(com.mindtravel.reduction.feature.voice.SpeechPlaybackFact(kind, true, JSONObject(value.toString())
            .put("boundary", "browser_audio_resource")))
        return true
    }

    @Volatile
    private var current = 0L

    @Volatile
    private var started = false
    private var onStart: () -> Unit = {}

    @Synchronized override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
        stop()
        val session = sessions.incrementAndGet()
        current = session
        started = false
        this.onStart = onStart
        ending[session] = onDone
        playbackSourceCounts[session] = 0
        return session
    }

    override suspend fun send(pcm: ByteArray, token: Long): Boolean = synchronized(this) {
        if (token == 0L || token != current) return@synchronized false
        play(token, pcm)
        if (!started) {
            started = true
            onMain { if (token == current) onStart() }
        }
        true
    }

    @Synchronized override fun finish(token: Long) {
        if (token == 0L || token != current) return
        page.audioEnd(token, playbackGeneration)
    }

    @Synchronized override fun stop() {
        if (current != 0L) {
            playbackObservers[current]?.invoke(com.mindtravel.reduction.feature.voice.SpeechPlaybackFact("stopped", false,
                JSONObject().put("session", current).put("observation", "stop_requested")))
            ending.remove(current)
            page.audioStop(current, playbackGeneration)
        }
        current = 0L
    }

    /** A sound on its own, such as a cue: played after whatever is already sounding. */
    @Synchronized fun play(session: Long, pcm: ByteArray) {
        if (pcm.size >= 2) playbackSourceCounts.computeIfPresent(session) { _, count -> count + 1 }
        page.audio(session, pcm, playbackGeneration)
    }

    /** The page has played everything of [session]. */
    fun played(session: Long) {
        val done = ending.remove(session) ?: return
        playbackObservers[session]?.invoke(com.mindtravel.reduction.feature.voice.SpeechPlaybackFact("completed", false,
            JSONObject().put("session", session).put("observation", "legacy_page_duration_timer")))
        onMain {
            synchronized(this) {
                if (session == current) { current = 0L; done() }
            }
        }
    }
}

class Desktop(private val data: File, val configDir: File, private val port: Int = 8780) : ToolApprovalHost {
    private val windowsAccount by lazy { WindowsAccountHttp(configDir) { personalStore.libraryId.value } }
    fun resumePendingTaskAnswers() {
        scope.launch {
            conversation.resumePendingTaskAnswers()
            deliverQueuedTaskAnswers()
        }
    }

    private fun answerAuthorized(binding: WorkOrders.AnswerBinding): Boolean =
        (binding.origin.isEmpty() || binding.origin == phoneAssistant.activeSource()) &&
            (binding.project.isEmpty() || binding.scope == chiefs.questionScope(binding.project))

    private fun deliverQueuedTaskAnswers() {
        orders.pendingDeliveries().forEach(::deliverTaskAnswer)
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
        warning = { warning -> page.onError("diagnostic-storage", warning.optString("message", "诊断日志空间不足或保存失败，请迁移日志目录；已有记录不会自动删除。")) })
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
    private fun sendToDot(body: ByteArray, cancellation: com.mindtravel.reduction.core.CancelSignal,
                          timeoutSeconds: Long = 180, onDelta: ((String) -> Unit)? = null,
                          diagnostic: com.mindtravel.reduction.diagnostics.DiagnosticContext? = null): String {
        val endpoint = System.getenv("REDUCTION_DOT_RESPONSES_URL")?.takeIf { it.isNotBlank() }
            ?: "http://127.0.0.1:8788/v1/responses".takeIf { DesktopRuntime.windows }
        return if (endpoint != null) {
            dotHttp.post(endpoint, body, cancellation, java.time.Duration.ofSeconds(timeoutSeconds), onDelta, diagnostic)
        } else {
            val command = com.mindtravel.reduction.hardware.pc.PcModelCommands.DOT
            val lines = DotResponseLines(onDelta, diagnostic)
            var received = false
            try {
                LocalShell().run(command.replace("--max-time 180", "--max-time $timeoutSeconds"),
                    body, cancellation, lines::accept)
                received = true
            } catch (error: Exception) {
                diagnostic?.failure("model.transport.failure", error, JSONObject().put("boundary", "dot.local_shell"))
                throw error
            } finally { lines.close(received) }
            lines.result()
        }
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
    // The relay keeps a background turn alive through upstream recovery and sends SSE
    // keepalives. Give workspace work a bounded budget that can outlast that recovery.
    private val workspaceGateway = modelGateway(dotStreamTimeoutSeconds = 600)
    private val orders = WorkOrders(File(data,"workspace-chiefs/work-orders.sqlite3"))
    private val materials=PersonalMaterials(File(data,"workspace-chiefs/materials"),com.mindtravel.reduction.chief.SelectedPersonalCards(personalStore),personalLog,File(data,"turn-replay"),memos,cards::cardWriteScope)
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
    private val agentRuns = run {
        val database = File(data, "harness.sqlite3")
        check(database.isFile || !File(data, "agent-runs.json").exists()) { "旧任务账本须先离线转换；原件未修改" }
        AgentRuns(com.mindtravel.reduction.core.journal.RunLedgerDatabase(JdbcLedger(database)), File(data, "agent-runs.json.events"))
    }.also { ledger ->
        ledger.reconcileReviewReceipts { review ->
            if (!review.launcherId.matches(Regex("(attempt|win)-[a-f0-9-]{36}"))) return@reconcileReviewReceipts false
            val dir = File(data, "native-agent-runs/${review.launcherId}")
            runCatching {
                check(File(dir, "exit").readText().trim() == "0")
                val final = File(dir, "final-reply.md").readText().trim().replace("\r\n", "\n")
                val last = File(dir, "events").useLines { lines -> lines.mapNotNull {
                    val event = JSONObject(it)
                    if (event.optString("type") == "item.completed") event.optJSONObject("item")
                        ?.takeIf { item -> item.optString("type") == "agent_message" }?.optString("text") else null
                }.lastOrNull() }
                final.lineSequence().first() == review.reviewVerdict && final == last?.trim()?.replace("\r\n", "\n")
            }.getOrDefault(false)
        }
    }
    private val agentWorkflow = AgentWorkflow(File(data, "agent-workflow.json"))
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
    private val pdfTranslation = com.mindtravel.reduction.feature.chat.model.PdfTranslation(routingGateway, settings::load)
    private val workspaceCardTools = WorkspaceCardTools(
        File(data,"workspace-chiefs/card-libraries"), cardSources, publicCardPrivacy)
    private val chiefs = ChiefOffice(File(data,"workspace-chiefs"),settings::load,workspaceGateway,orders,materials,LegacyOrderEvidence(agentRuns,agentWorkflow), models.searchGateway, cardSources, toolPlugins, listOf(data, configDir),
        { chief -> StaffDirectory(chief,agentRuns,agentWorkflow,orders) { settings.load().agentDirectories } },
        { cfg, project, root, liveLibrary ->
            if (liveLibrary) CardTool(cards, cardFiles, cfg, cardSources, libraryRoot = root)
            else workspaceCardTools.forWorkspace(cfg, project, root)
        }, cardReadTools = { checkAccess -> com.mindtravel.reduction.feature.chat.model.tools.CardReadTools(cards,checkAccess).tools() },
        updateWorkspaceAccess = ::updateWorkspaceAccess) { integrationConfig.get(IntegrationConfig.ALPHAXIV_KEY) }
    /** Optional external interfaces; each has its own tool and its own card. */
    private val integrations = Integrations(cards, integrationConfig)
    private val runMonitor = AgentRunMonitor(
        executorFor = { cfg ->
            if (DesktopRuntime.windows) {
                WindowsAgentLauncher(File(data, "native-agent-runs"))
            } else {
                SshStaffExecutor(
                    gateway = LocalShell(),
                    profile = PcProfile(cfg.pcHost, cfg.pcPort, cfg.pcUser),
                    localScope = data.canonicalPath
                ) { resourceText("harness/run-agent.sh") }
            }
        },
        projectWorkspaceScript = { resourceText("harness/project_workspace.py") },
        agentRuns = agentRuns,
        agentWorkflow = agentWorkflow
    )
    private val staffDirectory get() = chiefs.directory
    private fun delegateTask(
        cfg: AppSettings, turn: String, text: String,
        origin: com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin?, phone:Boolean=false,
        access: AssistantWorkspaceAccess = AssistantWorkspaceAccess.resolve(cfg, chiefs::questionScope),
        target: ChiefNotificationTarget? = origin?.let {
            ChiefNotificationTarget(ChiefNotificationTarget.DESKTOP, turn, it.messageId, it.at)
        }
    ): DelegateTaskTool? {
        return DelegateTaskTool.create(access.applyTo(cfg), turn, text, { chiefs.submitForConversation(it, target) },
            chiefs::receipt, chiefs::report, chiefs::pendingReports,
            control = { project, ticket, action -> chiefs.change(project, ticket, action); Unit },
            askUser = { project, requestTurn, prompt -> if (phone) chiefs.askUser(project,requestTurn,prompt,emptyList()) else recordSpokenQuestion(project, requestTurn, prompt, emptyList()) },
            origin = origin, selectedCardId = { name -> cards.idOf(name).value },
            stillAuthorized = { access == AssistantWorkspaceAccess.resolve(settings.load(), chiefs::questionScope) })
    }
    private val phoneAssistant = PhoneAssistantEndpoint(configDir, settings::load,
        chiefs::questionScope, libraryIdentity = { sync.desktopControlIdentity() },
        pendingNotifications = { source ->
            chiefs.pendingNotifications(source, ChiefNotificationTarget.DESKTOP).apply {
                for (event in objects()) if (event.optBoolean("mirrored")) {
                    conversation.displayedChiefResult(event.getString("id"))?.let { event.put("displayed", it) }
                }
            }
        },
        acknowledgeNotification = { source, id -> chiefs.acknowledgeNotification(source, id, ChiefNotificationTarget.DESKTOP) },
        queryCodex = { body, signal, diagnostic -> codex.post(body, signal, diagnostic) },
        queryDot = { body, signal, diagnostic -> sendToDot(body, signal, timeoutSeconds = 45, diagnostic = diagnostic) },
        streamDot = { body, signal, diagnostic, delta -> sendToDot(body, signal, onDelta = delta, diagnostic = diagnostic) },
        apiGateway = routingGateway, packages = toolPlugins.packages,
        assistantTools = { toolPlugins.assistantTools(AssistantToolExposure.PAIRED_PHONE) }, taskView=::phoneTask) { cfg, access, turn, text, target ->
        val origin = target?.let { com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin(it.originMessageId, it.originAt) }
        delegateTask(cfg, turn, text, origin, phone = true, access = access, target = target)
    }
    private fun phoneTask(action:String,args:JSONObject):Any = when(action) {
        "chief-question-scope" -> chiefs.questionScope(args.getString("project"))
        "chief-briefing" -> chiefs.consultContext(args.getString("project"),args.getString("question"))
        "register-question" -> {
            val turn = java.util.UUID.fromString(args.getString("turn")).toString()
            val project = args.getString("project")
            chiefs.askUser(project,turn,args.getString("question"),emptyList(),args.getString("scope").takeIf { project.isNotEmpty() },args.optString("subjectContext"))
            JSONObject().put("protocol","workspace-question").put("received",turn)
        }
        else -> workspaceTask(action, args, pairedPhone = true) ?: error("手机未获准执行此工作区操作")
    }

    private fun workspaceTask(action: String, args: JSONObject, pairedPhone: Boolean): Any? {
        fun readBound(load: () -> JSONObject) = if (pairedPhone) staffDirectory.phoneRead(args, load) else load()
        return when (action) {
            "questions" -> chiefs.questions().let { list ->
                if (pairedPhone) JSONArray(list.objects().filter { q ->
                    q.optString("project").let { it.isEmpty() || chiefs.questionScope(it).isNotBlank() }
                }) else list
            }
            "answer" -> {
                val project = args.getString("project")
                require(!pairedPhone || project.isEmpty() || chiefs.questionScope(project).isNotBlank()) { "工作区未绑定" }
                answerQuestion(args, if (pairedPhone) checkNotNull(phoneAssistant.activeSource()) else "")
            }
            "topics" -> JSONObject(TicketTopics.labels)
            "record" -> when {
                args.optString("view") == "dependencies" -> staffDirectory.dependencyRecord(args)
                pairedPhone -> staffDirectory.phoneRecord(args)
                else -> null
            }
            "directory" -> if (pairedPhone) staffDirectory.phoneDirectory() else staffDirectory.directory()
            "tasks" -> if (pairedPhone) staffDirectory.phoneTasks(args) else staffDirectory.tasks(
                args.getString("project"), args.optString("filter", "all"), args.optInt("offset", 0),
                args.optString("topic", "all"), args.optBoolean("overview"))
            "order" -> if (pairedPhone) staffDirectory.phoneOrder(args) else staffDirectory.order(args.getString("project"), args.getString("id"))
            "order-review-material" -> readBound { chiefs.reviewMaterial(args) }
            "frozen-card-page" -> readBound { chiefs.frozenCardPage(args.getString("project"), args, desktopArchive = !pairedPhone) }
            "task-original" -> readBound { chiefs.taskOriginal(args) }
            "report-page" -> readBound { chiefs.reportPage(args) }
            "task-original-options" -> if (pairedPhone) null else chiefs.taskOriginalOptions(args)
            "detail" -> readBound {
                chiefs.view(args.getString("project"), args.getString("id")).apply {
                    if (pairedPhone) {
                        remove("root")
                        remove("artifactDir")
                    }
                }
            }
            else -> null
        }
    }
    private val chat = ChatController(
        settingsRepository = settings,
        consultation = { _,project,question -> chiefs.consultContext(project,question) },
        onChiefQuestion = { _,project,scope,turn,prompt,request ->
            pendingQuestion=SpokenQuestion(prompt,emptyList(),chiefs.askUser(project,turn,prompt,emptyList(),scope,request))
        },
        capabilities = { _, turn, text, origin, signal ->
            signal.ensureActive()
            com.mindtravel.reduction.feature.chat.ui.AssistantTurnCapabilities(
                delegateTask(settings.load(), turn, text, origin), toolPlugins.assistantTools(AssistantToolExposure.LOCAL).tools +
                    if (toolPlugins.permits("opencode")) openCodeHarness.tools().map(toolPlugins::guard) else emptyList()
            ) { prompt, request ->
                if (pendingQuestion == null) recordSpokenQuestion("",turn,prompt,emptyList(),request)
            }
        },
        chatEngine = ChatSession(routingGateway),
        speech = speech,
        say = { cue -> audio?.play(cues.sound(cue)) ?: pageSpeech.play(0, cues.sound(cue)) },
        emitter = page,
        scope = scope
    )
    private val conversation: Conversation = Conversation(
        settingsRepository = settings,
        history = HistoryRepository(personalStore, File(data, "chat_history.json.context")),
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
            val binding = orders.answerBinding(version)
            val authorized = { binding != null && answerAuthorized(binding) }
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
        pendingQuestion=SpokenQuestion(prompt,choices,chiefs.askUser(project,turn,prompt,choices,subjectContext=subjectContext))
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
    @Synchronized private fun petState(): String = JSONObject().put("choices", JSONArray(petChoices))
        .put("state", when {
            petListening -> "listening"
            petSpeaking -> "speaking"
            chat.isBusy() -> "thinking"
            else -> "idle"
        })
        .put("line", petLine).put("lineId", petLineId).put("kind", petKind).put("skin", currentPetSkin)
        .apply {
            petQuestion?.let { put("questionRef",it) }
            petReview?.let { (id, name) -> put("reviewId", id).put("reviewCard", name) }
        }
        .put("ready", settings.load().apiKey.isNotBlank())
        .toString()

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
        runMonitor.reconcileWorkflow(settings.load())
        AgentActivity.onChange = { page.onAgentActivity(AgentActivity.json(agentRuns.all(), agentWorkflow)) }
        agentRuns.onChange = {
            page.onAgentActivity(AgentActivity.json(agentRuns.all(), agentWorkflow))
        }
        agentWorkflow.onChange = {
            page.onAgentActivity(AgentActivity.json(agentRuns.all(), agentWorkflow))
        }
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
        startChiefNotifications()
        // Existing staff continue reporting to the task ledger independently of chat.
        scope.launch(Dispatchers.IO) {
            while (true) {
                try {
                    runMonitor.poll(settings.load())
                } catch (error: Exception) {
                    System.err.println("Agent progress: " + error.message)
                }
                kotlinx.coroutines.delay(5000)
            }
        }
        cues.prepare()
    }

    private fun startChiefNotifications() {
        val ready = Channel<Unit>(Channel.CONFLATED)
        val wake: () -> Unit = { ready.trySend(Unit); Unit }
        chiefs.onNotificationReady = wake
        conversation.onChiefDeliveryReady = wake
        conversation.onChiefDelivery = { id, text ->
            if (!petListening) {
                if (petQuestion == null) petSays(text)
                speech.autoReadIfIdle(id, text, conversation.diagnosticContextForMessage(id))
            }
        }
        scope.launch(Dispatchers.IO) {
            for (signal in ready) {
                try {
                    val source = phoneAssistant.activeSource()
                    val batch = chiefs.pendingNotifications(ChiefNotificationTarget.DESKTOP, source)
                    for (index in 0 until batch.length()) {
                        val event = batch.getJSONObject(index)
                        if (!conversation.acceptChiefNotification(event)) {
                            // Wait for an active reply to release the conversation, or retry a failed history write.
                            kotlinx.coroutines.withTimeoutOrNull(2000) { ready.receive() }
                            wake()
                            break
                        }
                        val acknowledged = chiefs.acknowledgeNotification(ChiefNotificationTarget.DESKTOP, event.getString("id"), source)
                        if (!acknowledged) conversation.diagnosticContext(event.getString("originMessageId"))
                            ?.child("notification", JSONObject().put("deliveryId", event.getString("id")))
                            ?.event("notification.ack.failed", JSONObject().put("acknowledged", false).put("reason", "business_ack_refused"), "failed")
                        if (index == batch.length() - 1) wake()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.add("Chief 交付稍后补送：" + e.javaClass.simpleName)
                    kotlinx.coroutines.delay(2000)
                    wake()
                }
            }
        }
        wake() // Recover publications committed before the previous process stopped.
    }

    override fun requestToolApproval(title: String, message: String, callback: (Boolean) -> Unit) {
        val id = approvalIds.incrementAndGet().toString()
        approvals[id] = callback
        page.askApproval(id, title, message)
    }

    // ── the web server ──────────────────────────────────────────────────────


    private fun deliverTaskAnswer(delivery: WorkOrders.AnswerDelivery) {
        if (!answerAuthorized(delivery.binding)) return
        val deliveryId = "answer-${delivery.version}"
        val session = java.util.UUID.nameUUIDFromBytes(deliveryId.toByteArray(Charsets.UTF_8)).toString()
        if (conversation.submit(delivery.message, delivery.note, emptyList(), trace = session, deliveryId = deliveryId, privateRouting = true))
            orders.finishDelivery(delivery.version)
    }

    private fun answerQuestion(args:JSONObject, origin: String):JSONObject {
        chiefs.answerQuestion(args, origin, ::deliverTaskAnswer)
        return JSONObject().put("ok",true)
    }

    fun handle(exchange: HttpExchange) {
        val headers=exchange.requestHeaders
        val path = exchange.requestURI.path
        val origin = headers.getFirst("Origin")
        val opaqueGazeAsset = origin == "null" && exchange.requestMethod == "GET" &&
            path.startsWith("/gaze-webgazer/vendor/") && ".." !in path
        if (headers["Host"]?.size!=1 || (headers["Origin"]?.size ?: 0)>1 ||
            !LocalOrigin.allows(port,headers.getFirst("Host"),if (opaqueGazeAsset) null else origin)) {
            return reply(exchange,403,"{}")
        }
        if (path == "/account-client") {
            val (status, body) = windowsAccount.respond(exchange)
            return reply(exchange, status, body)
        }
        if (path == "/personal/health") {
            if (exchange.requestMethod != "GET") return reply(exchange, 405, "{}")
            if (headers.getFirst("X-Reduction") != "1") return reply(exchange, 403, "{}")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            return reply(exchange, 200, sync.health().toString())
        }
        if (exchange.requestMethod == "GET" && path == "/events") return page.serve(exchange)
        if (exchange.requestMethod == "GET" && path == "/pet") return reply(exchange, 200, petState())
        if (exchange.requestMethod == "GET" && path == "/runtime-identity.json") {
            val identity = WindowsPackage.identity ?: return reply(exchange, 404, "{}")
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            return reply(exchange, 200, identity.toString())
        }
        if (exchange.requestMethod == "GET") return serveFile(exchange, path)
        // Only this page may give orders: a request from any other site cannot carry this header.
        if (exchange.requestHeaders.getFirst("X-Reduction") != "1") return reply(exchange, 403, "{}")
        if (path == "/pet/annotation") {
            exchange.responseHeaders.set("Cache-Control","no-store")
            if (exchange.requestMethod != "POST") return reply(exchange,405,"{}")
            if (origin != null || !exchange.remoteAddress.address.isLoopbackAddress) return reply(exchange,403,"{}")
            if (!headers.getFirst("Content-Type").orEmpty().substringBefore(';').trim().equals("application/json",true))
                return reply(exchange,415,"{}")
            if (!annotationReaders.tryAcquire()) return reply(exchange,429,"{}")
            try {
                val raw = exchange.requestBody.readNBytes(PenAnnotations.MAX_BODY + 1)
                if (raw.size > PenAnnotations.MAX_BODY) return reply(exchange,413,"{}")
                val input = org.json.JSONTokener(raw.toString(Charsets.UTF_8))
                val request = input.nextValue()
                require(request is JSONObject && input.nextClean() == 0.toChar())
                return reply(exchange,200,annotations.handle(request).toString())
            } catch (e: PenAnnotations.Rejected) {
                return reply(exchange,e.status,JSONObject().put("error",e.message).toString())
            } catch (e: IllegalArgumentException) {
                return reply(exchange,400,"{\"error\":\"圈画请求无效\"}")
            } catch (e: org.json.JSONException) {
                return reply(exchange,400,"{\"error\":\"圈画请求无效\"}")
            } finally {
                annotationReaders.release()
            }
        }
        if (path.startsWith("/diagnostics/")) {
            if (exchange.requestMethod != "POST") return reply(exchange,405,"{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress || headers.getFirst("Authorization") != assistantAuthorization)
                return reply(exchange,403,"{}")
            exchange.responseHeaders.set("Cache-Control","no-store")
            val raw = exchange.requestBody.readNBytes(16385)
            if (raw.size > 16384) return reply(exchange,413,"{}")
            return try {
                val args = JSONObject(raw.toString(Charsets.UTF_8))
                if (path == "/diagnostics/evidence-bytes") {
                    val reference = args.getJSONObject("ref")
                    diagnosticLog.copyEvidence(reference, java.io.OutputStream.nullOutputStream())
                    exchange.responseHeaders.set("Content-Type", "application/octet-stream")
                    exchange.sendResponseHeaders(200, reference.getLong("bytes"))
                    exchange.responseBody.use { diagnosticLog.copyEvidence(reference, it) }
                    return
                }
                val result = when(path) {
                    "/diagnostics/status" -> diagnosticLog.status()
                    "/diagnostics/catalog" -> JSONObject().put("version", com.mindtravel.reduction.diagnostics.DiagnosticContract.VERSION)
                        .put("profiles", JSONArray(com.mindtravel.reduction.diagnostics.DiagnosticContract.profiles.toList()))
                        .put("events", com.mindtravel.reduction.diagnostics.DiagnosticContract.catalog())
                    "/diagnostics/verify", "/diagnostics/report" -> {
                        val report = diagnosticLog.verifyTrace(args.getString("traceId")) { request ->
                            val personal = conversation.diagnosticEvidence(request)
                            if (personal.optBoolean("verified")) personal
                            else if (request.optString("eventType").startsWith("plugin.configuration.")) toolPlugins.configurationEvidence(request)
                            else chiefs.diagnosticEvidence(request)
                        }
                        if (path == "/diagnostics/report") diagnosticLog.persistVerification(report) else report
                    }
                    "/diagnostics/legacy-trace" -> diagnosticLog.readLegacyTraceReport(args.getString("traceId"))
                    "/diagnostics/traces" -> JSONObject().put("traces",JSONArray(diagnosticLog.traceIds()))
                    "/diagnostics/trace" -> diagnosticLog.readTraceReport(args.getString("traceId"))
                    "/diagnostics/evidence" -> JSONObject().put("base64",Base64.getEncoder().encodeToString(diagnosticLog.readEvidence(args.getJSONObject("ref"))))
                    else -> return reply(exchange,404,"{}")
                }
                reply(exchange,200,result.toString())
            } catch (_: IllegalArgumentException) { reply(exchange,400,"{}") }
              catch (_: org.json.JSONException) { reply(exchange,400,"{}") }
              catch (_: java.io.IOException) { reply(exchange,503,"{\"error\":\"evidence_unavailable\"}") }
        }
        if (path == "/capture/v2/microphones") {
            val settings = microphones ?: return reply(exchange, 404, "{}")
            if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
            if (!exchange.remoteAddress.address.isLoopbackAddress) return reply(exchange, 403, "{}")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            val bytes = exchange.requestBody.readNBytes(1025)
            if (bytes.size > 1024) return reply(exchange, 413, "{}")
            return try {
                reply(exchange, 200, settings.settings(JSONObject(bytes.toString(Charsets.UTF_8))).toString())
            } catch (error: CaptureFailure) {
                reply(exchange, error.status, JSONObject().put("error", error.code).toString())
            } catch (_: IllegalArgumentException) {
                reply(exchange, 400, "{}")
            } catch (_: org.json.JSONException) {
                reply(exchange, 400, "{}")
            } catch (_: Exception) {
                reply(exchange, 503, "{}")
            }
        }
        if (path.startsWith("/capture/v2/")) {
            try {
                val result = if (path.startsWith("/capture/v2/audio/")) {
                    require(exchange.requestMethod == "PUT")
                    val bytes = exchange.requestBody.readNBytes(CaptureCoordinator.MAX_AUDIO_BYTES+1)
                    require(bytes.size <= CaptureCoordinator.MAX_AUDIO_BYTES)
                    captures.upload(path.removePrefix("/capture/v2/audio/"),
                        headers.getFirst("X-Capture-Owner").orEmpty(),headers.getFirst("X-Capture-Epoch").orEmpty(),
                        headers.getFirst("X-Capture-Token").orEmpty(),bytes)
                } else {
                    require(exchange.requestMethod == "POST")
                    val bytes = exchange.requestBody.readNBytes(16_385)
                    require(bytes.size <= 16_384)
                    val request = JSONObject(bytes.toString(Charsets.UTF_8))
                    when {
                        path == "/capture/v2/owners" -> captures.register(request)
                        path.matches(Regex("/capture/v2/owners/[a-f0-9-]{36}/renew")) -> captures.renew(path.split('/')[4],request)
                        path == "/capture/v2/commands" -> {
                            if (request.optString("action") == "Begin") {
                                if (request.optString("purpose") == "Annotation" && !toolPlugins.annotationAvailable()) throw CaptureFailure("PluginDisabled",403)
                                if (settings.load().apiKey.isBlank()) throw CaptureFailure("NotConfigured")
                                speech.stop(notify=false)
                            }
                            captures.command(request)
                        }
                        else -> throw CaptureFailure("UnknownCaptureRoute",404)
                    }
                }
                return reply(exchange,200,result.toString())
            } catch (error: CaptureFailure) {
                return reply(exchange,error.status,JSONObject().put("error",error.code).toString())
            } catch (error: IllegalArgumentException) {
                return reply(exchange,400,JSONObject().put("error","InvalidCaptureRequest").toString())
            } catch (error: org.json.JSONException) {
                return reply(exchange,400,JSONObject().put("error","InvalidCaptureRequest").toString())
            }
        }
        if (path == "/model/codex/responses" || path == "/model/v1/responses") {
            if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
            if (headers.getFirst("Authorization") == null) {
                exchange.responseHeaders.set("WWW-Authenticate", "Bearer realm=\"Reduction\"")
                return reply(exchange, 401, "{}")
            }
            if (headers.getFirst("Authorization") != assistantAuthorization) return reply(exchange, 403, "{}")
            val limit = 48 * 1024 * 1024
            val body = exchange.requestBody.readNBytes(limit + 1)
            if (body.size > limit) return reply(exchange, 413, "{}")
            val protocol = path == "/model/v1/responses"
            val result = try {
                val signal = com.mindtravel.reduction.core.CancelSignal()
                if (protocol) com.mindtravel.reduction.model.chat.HarnessProtocol.respond(
                    JSONObject(body.toString(Charsets.UTF_8)), settings.load().roleModels, routingGateway, signal
                ).toString() else codex.post(body, signal)
            } catch (error: Exception) {
                val status = when (error) {
                    is IllegalArgumentException, is org.json.JSONException -> 400
                    is com.mindtravel.reduction.core.HttpStatusException -> error.status
                    is com.mindtravel.reduction.core.NetworkException -> 503
                    else -> 502
                }
                return reply(exchange, status, JSONObject().put("error", JSONObject()
                    .put("code", if (status == 400) "invalid_request" else "model_error")
                    .put("message", error.message?.take(180) ?: "模型请求失败")).toString())
            }
            val bytes = result.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", if (protocol) "application/json; charset=utf-8" else "text/event-stream; charset=utf-8")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            return
        }
        if (path == "/card-source/pdf") {
            if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
            val raw = exchange.requestBody.readNBytes(16385)
            if (raw.size > 16384) return reply(exchange, 413, "{}")
            val pdf = runCatching {
                val args = bridgeArguments(raw)
                cardSources.readPdf(args.getString(0), args.getString(1), settings.load())
            }.getOrElse { return reply(exchange, 400, """{"error":"pdf_unavailable"}""") }
            exchange.responseHeaders.set("Content-Type", "application/pdf")
            exchange.responseHeaders.set("Content-Disposition", "attachment")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, pdf.size.toLong())
            exchange.responseBody.use { it.write(pdf) }
            return
        }
        if (path.startsWith("/chief/") || path.startsWith("/assistant/")) {
            val action = path.substringAfterLast('/')
            val nativeControl = action in setOf("submit","resume","cancel","report","question","refresh-question-wording")
            if (path != (if (nativeControl) "/assistant/$action" else "/chief/$action")) return reply(exchange,404,"{}")
            if (nativeControl && headers.getFirst("Authorization") != assistantAuthorization) return reply(exchange,403,"{}")
            if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
            val raw = exchange.requestBody.readNBytes(65537)
            if (raw.size > 65536) return reply(exchange, 413, "{}")
            return try {
                val args = JSONObject(String(raw, Charsets.UTF_8))
                val result: Any = when (action) {
                    "tool-plugins" -> synchronized(toolPlugins) {
                        if (args.optString("action") == "gaze-module") {
                            val entry = toolPlugins.packages.active("gaze")
                            require(entry != null && entry.id == args.getString("id") && entry.epoch == args.getString("epoch"))
                            JSONObject().put("wasm",entry.provider.getString("wasm"))
                        } else (if (args.optString("id") == "opencode" && args.opt("enabled") == false)
                            openCodeHarness.changePermissions { toolPlugins.settings(args) }
                        else toolPlugins.settings(args)).also {
                            if (args.length() > 0) {
                                if (!toolPlugins.annotationAvailable()) {
                                    annotations.revokeIfDisabled()
                                    captures.revokeAnnotation()
                                }
                                page.gazeSelection(toolPlugins.gazeBinding())
                            }
                        }
                    }
                    "phone-invitation" -> {
                        exchange.responseHeaders.set("Cache-Control", "no-store")
                        val action = args.getString("action")
                        require(args.keySet() == if (action == "replace") setOf("action", "peer") else setOf("action"))
                        when (action) {
                            "create" -> JSONObject().put("code",sync.issueInvitation())
                            "replace" -> JSONObject().put("code",sync.issueInvitation(args.getString("peer")))
                            "cancel" -> { sync.cancelInvitation(); JSONObject().put("ok",true) }
                            else -> error("未知的连接码操作")
                        }
                    }
                    "phone-assistant-settings" -> {
                        exchange.responseHeaders.set("Cache-Control", "no-store")
                        val operation = args.getString("action")
                        require(args.keySet() == if (operation == "grant") setOf("action","peer") else setOf("action"))
                        if (operation == "revoke") sync.cancelInvitation()
                        phoneAssistant.manage(operation,args.optString("peer").ifBlank { null }).also {
                            it.put("invitationPending", sync.hasPendingInvitation())
                            if (operation == "revoke") chat.cancelUnauthorized()
                        }
                    }
                    "research-settings" -> try {
                        integrationConfig.alphaXivSettings(args)
                    } catch (_: java.io.IOException) {
                        error("无法读写本机插件配置")
                    }
                    "refresh-question-wording" -> chiefs.refreshQuestionWording(args.getString("project"))
                    "question" -> chiefs.askUser(args.getString("project"),args.getString("turn"),args.getString("question"),emptyList())
                    "workspaces" -> chiefs.workspaces()
                    "choose-folder" -> JSONObject().put("path", WorkspaceFolderPicker.choose(
                        args.optString("initial"), headers.getFirst("X-Reduction-Window")?.toLong()
                    ) ?: JSONObject.NULL)
                    "open-folder" -> { chiefs.openFolder(args.getString("project")); JSONObject().put("ok",true) }
                    "list" -> chiefs.summaries(args.getString("project"))
                    "topic" -> {
                        staffDirectory.setTopic(args.getString("project"),args.getString("target"),args.getString("topic"))
                        JSONObject().put("ok",true)
                    }
                    "receipt" -> chiefs.receipt(args.getString("project"),args.getString("id"))
                    "report" -> chiefs.report(args.getString("project"),args)
                    "revise-organization" -> { chiefs.reviseOrganization(args); JSONObject().put("ok",true) }
                    "approve-organization" -> chiefs.approveOrganization(args,cards,cardFiles::pending)
                    "publish-card" -> chiefs.publishCard(args,personalStore)
                    "paper-original" -> {
                        val bytes = chiefs.paperOriginal(args.getString("project"),args.getString("id"),args.getString("sha256"))
                        exchange.responseHeaders.set("Content-Type","application/pdf")
                        exchange.responseHeaders.set("Cache-Control","no-store")
                        exchange.responseHeaders.set("Content-Disposition","attachment; filename=\"original.pdf\"")
                        exchange.sendResponseHeaders(200,bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                        return
                    }
                    "approve-paper" -> JSONObject().put("card", chiefs.approvePaper(args.getString("project"),args.getString("id"),args.getString("sha256"),cards,args.optString("arxivId")))
                    "materials" -> chiefs.materialOptions(args)
                    "order-review" -> { chiefs.reviewOrder(args); JSONObject().put("ok",true) }
                    "order-evidence" -> { chiefs.recordEvidence(args); JSONObject().put("ok",true) }
                    "submit" -> JSONObject().put("id", chiefs.submit(args))
                    "task-submit" -> {
                        require(args.keySet() == setOf("project","goal","files","request") && args.getJSONArray("files").length() > 0) {
                            "请选择至少一份工作区原件"
                        }
                        JSONObject().put("id", chiefs.submit(args))
                    }
                    "resume", "cancel" -> {
                        chiefs.change(args.getString("project"), args.getString("id"), path.substringAfterLast('/'))
                        JSONObject().put("ok", true)
                    }
                    else -> workspaceTask(action, args, pairedPhone = false) ?: return reply(exchange, 404, "{}")
                }
                if (action == "task-original") exchange.responseHeaders.set("Cache-Control","no-store")
                reply(exchange, 200, result.toString())
            } catch (e: Exception) {
                if (e.message == null) {
                    System.err.println("Chief $action failed: ${e.javaClass.simpleName}, ${e.stackTrace.take(4).joinToString()}")
                }
                reply(exchange, 400, JSONObject().put("error", e.message ?: "工单操作失败").toString())
            }
        }
        val body = if (path == "/personal/join") {
            if (exchange.requestMethod != "POST") return reply(exchange,405,"{}")
            exchange.requestBody.readNBytes(4097).also { if (it.size>4096) return reply(exchange,413,"{}") }
        } else if (path == "/personal/parts") {
            if (exchange.requestMethod != "POST") return reply(exchange,405,"{}")
            val limit = SealedPersonalExchange.MAX_PART_PACKET
            exchange.requestBody.readNBytes(limit+1).also { if (it.size>limit) return reply(exchange,413,"{}") }
        } else if (path == "/control/exchange") {
            if (exchange.requestMethod != "POST") return reply(exchange,405,"{}")
            val limit=17*1024*1024
            exchange.requestBody.readNBytes(limit+1).also { if (it.size>limit) return reply(exchange,413,"{}") }
        } else if (path == "/bridge/saveCardSource") {
            if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
            val limit = 6 * 1_048_576 + 16384
            exchange.requestBody.readNBytes(limit + 1).also {
                if (it.size > limit) return reply(exchange, 413, "{}")
            }
        } else exchange.requestBody.readBytes()
        val query = exchange.requestURI.query.orEmpty()
        when {
            path.startsWith("/bridge/") -> {
                val method = path.removePrefix("/bridge/")
                val args = try {
                    bridgeArguments(body)
                } catch (_: Exception) {
                    return reply(exchange, 400, """{"error":"invalid_arguments"}""")
                }
                val result = try {
                    dispatchBridge(method, args)
                } catch (_: UnknownBridgeMethod) {
                    return reply(exchange, 404, """{"error":"unknown_method"}""")
                } catch (e: Exception) {
                    Logs.add("bridge $method failed: ${e.javaClass.simpleName}")
                    return reply(exchange, 500, """{"error":"execution_failed"}""")
                }
                reply(exchange, 200, JSONObject().put("result", if (result == null || result === Unit) JSONObject.NULL else result).toString())
            }
            path == "/pet/interrupt" -> {
                val saved = conversation.interrupt()
                speech.stop(notify = true)
                if (saved) reply(exchange, 200, petState())
                else reply(exchange, 503, """{"error":"处理已中断，取消状态未能保存，请重试"}""")
            }
            path == "/personal/join" -> {
                val response = runCatching {
                    sync.acceptInvitation(JSONObject(String(body,Charsets.UTF_8)),phoneAssistant::authorizeLibraryPeer)
                }.getOrElse { return reply(exchange,400,"{}") }
                exchange.responseHeaders.set("Cache-Control","no-store")
                reply(exchange,200,response.toString())
            }
            path == "/control/exchange" -> {
                val response=try {
                    sync.acceptControl(JSONObject(String(body,Charsets.UTF_8))) { identity, clear ->
                        require(clear.optString("protocol")==PhoneAssistantEndpoint.PROTOCOL)
                        phoneAssistant.handle(identity,clear,clear.toString().toByteArray(Charsets.UTF_8).size)
                    }
                } catch (_:Exception) { return reply(exchange,403,"{}") }
                exchange.responseHeaders.set("Cache-Control","no-store")
                reply(exchange,200,response.toString())
            }
            path == "/sync" -> reply(exchange, 426, """{"error":"请升级两端 Reduction"}""")
            path == "/personal/pair" -> {
                if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
                val paired = runCatching { sync.pairDirect(JSONObject(String(body, Charsets.UTF_8))) }.getOrNull()
                    ?: return reply(exchange, 403, """{"error":"手机配对未通过"}""")
                exchange.responseHeaders.set("Cache-Control", "no-store")
                return reply(exchange, 200, paired.toString())
            }
            path == "/personal/exchange" || path == "/personal/parts" -> {
                if (exchange.requestMethod != "POST") return reply(exchange, 405, "{}")
                val result = try {
                    sync.acceptTransfer(JSONObject(String(body, Charsets.UTF_8)), path == "/personal/parts")
                } catch (error: Exception) {
                    Logs.add("Personal exchange rejected: " + error.javaClass.simpleName)
                    return reply(exchange, 400, """{"error":"个人库快照或配对无效"}""")
                }
                if (result.changed) {
                    page.gazeSelection(toolPlugins.broadcastGazeBinding())
                    conversation.reloadPersonalMessages()
                    memos.onChange()
                    appearance.onChange()
                    cards.onChange("")
                    if (result.conflicts.isNotEmpty()) page.onPersonalConflict(result.conflicts.size)
                }
                exchange.responseHeaders.set("Cache-Control", "no-store")
                return reply(exchange, 200, result.payload.toString())
            }
            path == "/audio-done" -> {
                val session = query.takeIf { it.startsWith("session=") }?.substringAfter("=")?.toLongOrNull()?.takeIf { it > 0 } ?: return reply(exchange, 400, "Invalid playback session")
                pageSpeech.played(session)
                reply(exchange, 200, "{}")
            }
            path == "/audio-observed" -> {
                if (body.size > 4096) return reply(exchange, 413, "{}")
                val observed = runCatching { pageSpeech.observed(JSONObject(String(body, Charsets.UTF_8))) }.getOrDefault(false)
                reply(exchange, if (observed) 200 else 409, JSONObject().put("accepted", observed).toString())
            }
            path == "/approve" -> {
                val answer = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrElse { return reply(exchange, 400, "Invalid approval") }
                val id = answer.opt("id") as? String
                val allowed = answer.opt("allowed") as? Boolean
                if (id.isNullOrBlank() || allowed == null || answer.length() != 2) return reply(exchange, 400, "Invalid approval")
                val callback = approvals.remove(id) ?: return reply(exchange, 409, "Unknown approval")
                callback(allowed)
                reply(exchange, 200, "{}")
            }
            else -> reply(exchange, 404, "{}")
        }
    }

    /** The calls the phone's page makes to its app, answered here. */
    private fun revealCardPath(path: String): Boolean {
        if (path.any { it.code < 32 } || path.startsWith("//") || path.startsWith("\\\\")) return false
        val local = DesktopRuntime.localPath(path)
        if (!local.isAbsolute || !local.exists()) return false
        val target = local.canonicalFile
        val command = if (DesktopRuntime.windows) {
            listOf(DesktopRuntime.explorer.path, "/select,", target.path)
        } else {
            listOf("xdg-open", (if (target.isDirectory) target else target.parentFile).path)
        }
        return runCatching { ProcessBuilder(command).start(); true }.getOrDefault(false)
    }

    private val publisher = com.mindtravel.reduction.hardware.pc.PcPublisher(LocalShell(), scope) {
        page.onPcPublish(it)
    }

    private fun persistSettings(current: AppSettings, proposed: AppSettings) {
        openCodeHarness.updatePermissions(current, proposed) {
            if (DesktopRuntime.windows) WindowsRunGrants.update(File(data, "native-agent-runs"), current, proposed) { settings.save(proposed, current) }
            else runMonitor.updatePermissions(current, proposed) { settings.save(proposed, current) }
        }
        chiefs.syncBindings()
        chat.cancelUnauthorized()
        scope.launch { deliverQueuedTaskAnswers() }
        cues.prepare()
    }

    private fun updateWorkspaceAccess(project: String, expectedRoot: String, writable: Boolean) {
        synchronized(settingsEditLock) {
            val current = settings.load()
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

    private fun bridge(method: String, args: JSONArray): Any? = when (method) {
        "loadSettings" -> settings.loadForUi()
        "installedModelProviders" -> JSONArray(toolPlugins.packages.installed().filter { it.kind == "model" && it.enabled }.map { it.modelProvider() }).toString()
        "saveSettings" -> synchronized(settingsEditLock) {
            val current = settings.load()
            val proposed = com.mindtravel.reduction.core.settings.SettingsEdit.read(args.getString(0)).resolve(current)
            persistSettings(current, proposed)
            true
        }
        "loadAppearance" -> appearance.export().toString()
        "setAppearance" -> appearance.set(args.getString(0), args.getString(1))
        "loadHistory" -> conversation.historyJson()
        "chatPageState" -> conversation.chatPageState(args.getString(0))
        "acknowledgeChatRender" -> conversation.acknowledgeChatRender(args.getString(0))
        "recordChatDraft" -> conversation.recordChatDraft(args.getString(0))
        "retryTaskAnswer" -> conversation.retryTaskAnswer(args.getString(0))
        "clearHistory" -> conversation.clear()
        "voiceStart" -> VoiceTrace.start(args.getString(0))
        "voiceRelease" -> VoiceTrace.mark(args.getString(0), "release")
        "voiceAsrFailed" -> VoiceTrace.mark(args.getString(0), "asrfailed")
        "submitVoice" -> conversation.submitVoice(args.getString(0), args.getString(1), args.getString(2))
        "submitText" -> conversation.submit(args.getString(0))
        "submitPictures" -> conversation.submitWithPictures(args.getString(0), args.getString(1))
        "cardDraftSnapshot" -> cardFiles.draft(args)
        "startPdfTranslation" -> pdfTranslation.start(args.getString(0))
        "pollPdfTranslation" -> pdfTranslation.poll(args.getString(0))
        "cancelPdfTranslation" -> { pdfTranslation.cancel(args.getString(0)); null }
        "reviewCardConflict" -> {
            val id = args.getString(0)
            val changes = args.getString(1)
            scope.launch(Dispatchers.IO) {
                val result = runCatching { com.mindtravel.reduction.feature.chat.model.reviewCardConflict(routingGateway,settings.load(),changes) }
                page.onCardConflictReview(id,result.getOrDefault("AI 暂不可用，请直接对照原文。"))
            }
            Unit
        }
        "cardExportFormats" -> CardExportRoutes.menu(CardExportRoutes.Host.WINDOWS).toString()
        "exportCard" -> {
            val format = args.getString(1)
            val (path, copied) = cardFiles.exportToClipboard(settings.load(), args.getString(0), format)
            if (copied) {
                "已复制到剪贴板：" + path
            } else "剪贴板写入失败，文件已导出到 " + path
        }
        "revealCardPath" -> revealCardPath(args.getString(0))
        "cardSourceShortcuts" -> cardSources.shortcuts()
        "cardSourceFolders" -> cardSources.folders()
        "listCardSource" -> cardSources.list(args.getString(0), args.getString(1), settings.load())
        "showCardSource" -> revealCardPath(cardSources.resolve(args.getString(0), args.getString(1), settings.load()).path)
        "readCardSource" -> runCatching {
            cardSources.read(args.getString(0), args.getString(1), settings.load())
        }.getOrElse {
            JSONObject().put("error", it.message ?: "读取失败，未在页内打开").toString()
        }
        "saveCardSource" -> runCatching {
            cardSources.save(args.getString(0), args.getString(1), args.getString(2), args.getString(3), settings.load())
        }.getOrElse { CardSources.SaveResult.FAILED }.wire
        "canShareCard" -> !cards.privateForSharing(args.getString(0))
        "agentActivity" -> AgentActivity.json(agentRuns.all(), agentWorkflow)
        "agentActivityHistory" -> AgentActivity.json(agentRuns.all(), agentWorkflow, Int.MAX_VALUE)
        "agentActivityDetail" -> AgentActivity.detail(agentRuns, agentWorkflow, ActivityTarget.decode(args.getString(0)))
        // The author's private log: read back by exchange id. Nothing here leaves the machine.
        "personalLog" -> personalLog.entries(args.getString(0))
        "personalLogSessions" -> personalLog.sessions()
        "personalLogCurrent" -> personalLog.session()
        "personalLogLocation" -> personalLog.location()
        "inspectReductionPanel" -> {
            require(DesktopRuntime.windows && args.length() == 0)
            val script = resourceText("inspect-panel.ps1")
            val command = java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
            val process = ProcessBuilder(DesktopRuntime.powershell.path, "-NoProfile", "-NonInteractive",
                "-EncodedCommand", command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("窗口检查超时")
            }
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (process.exitValue() == 0) JSONObject(output.trim()) else JSONObject().put("error", "窗口不可读取")
        }
        "listCards" -> cards.directoryJson()
        "importCard" -> CardDocument.from(args.getString(0))
        "cardComponents" -> com.mindtravel.reduction.card.CardComponentBridge.prepare(args.getString(0))
        "cardSuggestions" -> cards.suggestions.list(args.getString(0)).toString()
        "addCardSuggestion" -> cards.addSuggestion(args.getString(0),JSONObject(args.getString(1)))
        "resolveCardSuggestion" -> cards.resolveSuggestion(args.getString(0),args.getString(1))
        "readCard" -> cards.openDocument(args.getString(0))?.text.orEmpty()
        "cardPurpose" -> cards.purpose(args.getString(0))
        "cardWriteScope" -> cards.cardWriteScope()
        "cardEditorSnapshot" -> cards.cardEditorSnapshot(args.getString(0))
        "submitCardWrite" -> cards.submitCardWrite(args.getString(0)).also { result ->
            val receipt = JSONObject(result)
            if (receipt.optString("status") in setOf("saved", "saved-move-rejected")) {
                val request = JSONObject(args.getString(0))
                cardFiles.clearCommittedDraft(receipt.getString("cardId"), receipt.getString("revision"),
                    request.getString("content"))
            }
        }
        "resolveCardLink" -> cards.resolveLink(args.getString(0))
        "listTrashedCards" -> cards.trashListJson()
        "attachCardFile", "attachTextFile" -> { cards.attachFile(args.getString(0),args.getString(1),Base64.getDecoder().decode(args.getString(2))); true }
        "stageCardAttachment" -> cards.stageAttachment(args.getString(0), args.getString(1), Base64.getDecoder().decode(args.getString(2)))
        "releaseCardAttachment" -> cards.releaseStagedAttachment(args.getString(0))
        "projectPublicCard" -> articles.publicSource(args.getString(0))
        "publicCardCopy" -> articles.publicClipboard(args.getString(0), cards::requireShareable)
        "articleTemplate" -> JSONObject().put("template", articles.template()).put("style", articles.style())
            .put("problem", articles.templateProblem() ?: JSONObject.NULL).toString()
        "saveCardPage" -> runCatching { cards.savePage(args.getString(0), args.getInt(1), Base64.getDecoder().decode(args.getString(2))) }.getOrDefault(false)
        "cardPages" -> cards.pages(args.getString(0)).size
        "speak" -> speech.speak(args.getString(0), args.getString(1))
        "previewVoice" -> speech.previewVoice(args.getString(0), args.getString(1), args.getString(2))
        "stopSpeaking" -> speech.stop(notify = true)
        "clearAudioCache" -> speech.clearCache()
        "getAppInfo" -> "Reduction 电脑端 · 朗读缓存 %.1f MB".format(speech.cacheSizeMb())
        // Sound and microphone belong to this machine when it has them; the page asks before using its own.
        "nativeAudio" -> audio != null
        "requestMicPermission" -> page.onMicPermission(true)
        // To-dos as the review card shows them. A computer has no alarms, so nothing here is degraded.
        "memoView" -> MemoView.json(memos, reminders = null)
        "setMemoDone" -> try {
            memos.setDone(args.getInt(0), args.getBoolean(1)) != null
        } catch (_: MemoStore.SaveFailed) {
            false
        }
        "pcState" -> "connected"
        "pcPublish" -> { publisher.start(PcProfile("", user = ""), settings.load().pcProject); null }
        "pcConnected" -> true
        "voiceState" -> """{"state":"IDLE"}"""
        "updateState" -> "idle"
        "updateVersion", "floatingCard", "pcPublicKey" -> ""
        "floatCard", "setWakeWordEnabled" -> false
        else -> throw UnknownBridgeMethod()
    }

    private fun dispatchBridge(method: String, args: JSONArray): Any? {
        if (method == "submitCardWrite") {
            return personalLog.traceOperation("app.$method", ::cardWriteOutcome) { bridge(method, args) }
        }
        logBridge(method, args)
        return bridge(method, args)
    }

    private fun cardWriteOutcome(result: Any?): String =
        when ((result as? String)?.let { JSONObject(it).optString("status") }) {
            "created" -> "created"
            "saved" -> "saved"
            "saved-move-rejected" -> "saved-move-rejected"
            "moved" -> "moved"
            "deleted" -> "deleted"
            "restored" -> "restored"
            "version_conflict", "path_conflict", "operation_conflict" -> "conflict"
            "scope_changed", "not_found", "invalid" -> "rejected"
            "limit" -> "limit"
            else -> "unknown"
        }

    /**
     * What the page asked for, as one line in the private log. Only the name of the call and,
     * where it is not private, the thing it acted on: never settings, keys or command text.
     */
    private fun logBridge(method: String, args: JSONArray) {
        val id = when (method) {
            "voiceStart", "voiceRelease", "voiceAsrFailed" -> args.optString(0)
            else -> ""
        }
        if (id.isNotBlank()) personalLog.begin(id)
        if (method !in LOGGED_BRIDGE_CALLS) return
        val detail = when (method) {
            "pcExec" -> "chars=" + args.optString(1).length
            "floatCard", "readCard",
            "exportCard", "attachCardFile", "attachTextFile", "showCardSource", "listCardSource" -> args.optString(0)
            else -> ""
        }
        personalLog.action("app.$method", detail)
    }

    private fun serveFile(exchange: HttpExchange, path: String) {
        if (path.startsWith("/message-original/")) {
            val parts = path.removePrefix("/message-original/").split('/')
            val original = if (parts.size == 2) conversation.original(parts[0], parts[1]) else null
            if (original == null) return reply(exchange, 404, "")
            exchange.responseHeaders.set("Content-Type", original.first)
            exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
            exchange.responseHeaders.set("Content-Security-Policy", "default-src 'none'; sandbox")
            original.second.use { input ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { output -> input.copyTo(output) }
            }
            return
        }
        if (path.startsWith("/card-media/file/")) {
            val (blob, meta) = cardFiles.attachedFile(path.substringAfterLast('/')) ?: return reply(exchange, 404, "")
            exchange.responseHeaders.add("Content-Security-Policy", "sandbox; default-src 'none'")
            exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
            exchange.responseHeaders.add("Content-Type", meta.getString("type"))
            exchange.responseHeaders.add("Content-Disposition", "attachment")
            exchange.sendResponseHeaders(200, blob.length())
            exchange.responseBody.use { out -> blob.inputStream().use { it.copyTo(out) } }
            return
        }
        if (path.startsWith("/card-media/")) {
            // Pictures and sound kept with the cards, by their id.
            val file = cards.heldFile(path.removePrefix("/card-media/")) ?: return reply(exchange, 404, "")
            exchange.responseHeaders.add("Content-Type", TYPES[file.extension] ?: "application/octet-stream")
            exchange.sendResponseHeaders(200, file.length())
            exchange.responseBody.use { out -> file.inputStream().use { it.copyTo(out) } }
            return
        }
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        if (".." in name) return reply(exchange, 404, "")
        val resource = javaClass.classLoader.getResource(name) ?: return reply(exchange, 404, "")
        if (name == "gaze-webgazer/frame.html") {
            exchange.responseHeaders.add("Content-Security-Policy", "sandbox allow-scripts")
        } else if (name.startsWith("gaze-webgazer/vendor/")) {
            // The opaque tracker frame can fetch bundled models, but cannot read the app's API.
            exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
        }
        val type = TYPES[name.substringAfterLast('.')]
        exchange.responseHeaders.add("Content-Type", type ?: "application/octet-stream")
        if (name != "index.html" && (type != null || name.startsWith("gaze-webgazer/vendor/"))) {
            return serveWebAsset(exchange, resource)
        }
        val bytes = resource.readBytes()
        val content = if (name == "index.html") {
            // The phone's page, with the computer's stand-in for the app loaded ahead of it.
            String(bytes, Charsets.UTF_8).replace(
                "</head>", "<link rel=\"icon\" href=\"./icon.png\" />\n<link rel=\"stylesheet\" href=\"./desktop.css\" />\n<script src=\"./desktop.js\"></script>\n</head>"
            ).toByteArray(Charsets.UTF_8)
        } else {
            bytes
        }
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.sendResponseHeaders(200, content.size.toLong())
        exchange.responseBody.use { it.write(content) }
    }

    // Only JAR entries are immutable for this class loader. Development overlays may change in place.
    private val jarAssetTags = ConcurrentHashMap<String, String>()

    private fun serveWebAsset(exchange: HttpExchange, resource: URL) {
        exchange.responseHeaders.set("Cache-Control", "private, no-cache")
        val jarKey = resource.takeIf { it.protocol == "jar" }?.toExternalForm()
        val knownTag = jarKey?.let(jarAssetTags::get)
        if (knownTag != null && notModified(exchange, knownTag)) return

        val bytes = resource.readBytes()
        if (knownTag == null) {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val tag = "\"${HexFormat.of().formatHex(digest)}\""
            if (jarKey != null) jarAssetTags[jarKey] = tag
            if (notModified(exchange, tag)) return
        }
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun notModified(exchange: HttpExchange, tag: String): Boolean {
        exchange.responseHeaders.set("ETag", tag)
        val conditions = exchange.requestHeaders["If-None-Match"] ?: return false
        val matches = conditions.any { field ->
            field.trim() == "*" || field.split(',').any { it.trim().removePrefix("W/") == tag }
        }
        if (matches) {
            exchange.sendResponseHeaders(304, -1)
            exchange.close()
        }
        return matches
    }

    private fun reply(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun resourceText(name: String): String =
        javaClass.classLoader.getResourceAsStream(name)!!.use { String(it.readBytes(), Charsets.UTF_8) }

    private fun bundled(name: String): ByteArray =
        WavPcm.parse(javaClass.classLoader.getResourceAsStream(name)!!.use { it.readBytes() }).data

    private companion object {
        const val SAMPLE_RATE = 24_000

        /** Bridge calls that are the user's own actions, not a page reading what is already there. */
        val LOGGED_BRIDGE_CALLS = setOf(
            "saveSettings", "clearHistory", "voiceStart", "voiceRelease", "voiceAsrFailed",
            "addCardSuggestion", "resolveCardSuggestion", "speak", "stopSpeaking",
            "attachCardFile", "attachTextFile", "stageCardAttachment",
            "saveCardPage", "exportCard", "floatCard", "setMemoDone", "pcExec", "pcPublish", "reviewCardConflict",
            "checkUpdate", "installUpdate", "importCard", "showCardSource", "setWakeWordEnabled"
        )

        /** What the model is asked to do with a dictation. */
        val DICTATION get() = com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/dictation").body
        val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
            "png" to "image/png", "svg" to "image/svg+xml", "woff2" to "font/woff2", "woff" to "font/woff", "ttf" to "font/ttf",
            "json" to "application/json", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp", "gif" to "image/gif",
            "m4a" to "audio/mp4", "aac" to "audio/mp4", "mp3" to "audio/mpeg", "wav" to "audio/wav", "ogg" to "audio/ogg",
            "webm" to "audio/webm", "flac" to "audio/flac", "pdf" to "application/pdf", "mp4" to "video/mp4", "mov" to "video/quicktime",
            "wasm" to "application/wasm", "mjs" to "text/javascript; charset=utf-8", "bcmap" to "application/octet-stream", "pfb" to "application/octet-stream"
        )
    }
}
