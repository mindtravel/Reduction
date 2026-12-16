package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.runtimeadapter.span
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.storage.SqlRow
import com.mindtravel.reduction.runtime.api.storage.SqlSession
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.DiagnosticChatGateway
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synthetic request-build benchmark: 2,000 text messages plus 10 images in a real SessionInbox.
 * The production NativeSessions, DiagnosticChatGateway, CompletionsModelSession and DiagnosticLog
 * paths run unchanged; only the model transport is a local OkHttp interceptor.
 */
private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

class RequestBuildBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()

    private data class Timed(val started: Long, val ended: Long, val rows: Int = 0)

    private class TimingDatabase(private val delegate: SqliteDatabase) : SqliteDatabase {
        val historyReads = CopyOnWriteArrayList<Timed>()
        val beginSteps = CopyOnWriteArrayList<Timed>()
        private val lock = Any()
        private fun statements(sql: SqlSession) = mutableListOf<String>()
        private val sqlLog = ArrayList<String>()
        override fun <T> withSession(work: (SqlSession) -> T): T {
            val statements = CopyOnWriteArrayList<String>()
            val rows = AtomicInteger(0)
            val started = System.nanoTime()
            val result = try {
                delegate.withSession { session -> work(Wrap(session, statements, rows)) }
            } finally {
                val ended = System.nanoTime()
                if (statements.any { it.contains("FROM session_message") && it.contains("ORDER BY history_order") && !it.contains("UPDATE") && !it.contains("INSERT") })
                    historyReads.add(Timed(started, ended, rows.get()))
            }
            return result
        }
        override fun <T> transaction(work: (SqlSession) -> T): T {
            val statements = CopyOnWriteArrayList<String>()
            val rows = AtomicInteger(0)
            val started = System.nanoTime()
            val result = try {
                delegate.transaction { session -> work(Wrap(session, statements, rows)) }
            } finally {
                val ended = System.nanoTime()
                if (statements.any { it.contains("FROM session_message") && (it.contains("box IN ('nextTurn','nextStep')") || it.contains("box='nextStep'")) && it.startsWith("SELECT seq,value") })
                    beginSteps.add(Timed(started, ended, rows.get()))
                if (statements.any { it.contains("FROM session_message") && it.contains("ORDER BY history_order") && !it.contains("UPDATE") && !it.contains("INSERT") })
                    historyReads.add(Timed(started, ended, rows.get()))
            }
            return result
        }
        override fun afterCommit(action: () -> Unit) = delegate.afterCommit(action)
        override fun close() = delegate.close()
        private class Wrap(private val session: SqlSession, private val statements: MutableList<String>, private val rows: AtomicInteger) : SqlSession {
            override fun execute(sql: String, parameters: List<SqlValue>) { statements.add(sql); session.execute(sql, parameters) }
            override fun scan(sql: String, parameters: List<SqlValue>, visit: (SqlRow) -> Unit) {
                statements.add(sql)
                var count = 0
                session.scan(sql, parameters) { row -> count++; visit(row) }
                if (sql.contains("FROM session_message") && sql.contains("ORDER BY history_order")) rows.addAndGet(count)
            }
        }
    }

    private class RequestRecord(val requestId: String) {
        var modelRequestStart = 0L
        var modelRequestEnd = 0L
        var outerEntry = 0L
        var innerEntry = 0L
        var streamEnd = 0L
    }

    private data class WireCapture(val at: Long, val bytes: ByteArray)

    private class BenchmarkSession(
        val root: File,
        val template: File
    ) : AutoCloseable {
        val diagnosticsRoot = File(root, "diagnostics")
        val log = DiagnosticLog(diagnosticsRoot, build = "s49-benchmark", lowSpaceBytes = 0)
        val sessionRoot = File(root, "sessions")
        val sessionFile = File(sessionRoot, "sessions.sqlite")
        val info = SessionInfo("synthetic-master", "/synthetic/workspace", "Synthetic request build", SessionRole.orchestrator)
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", "deepseek-flash", "fixture-key")))
        val roles = RoleModels(profile, profile, profile)
        val span = log.span("synthetic-request-build", "workspace", JSONObject().put("workspaceId", "synthetic").put("sessionId", info.id))
        val diagnostics = WorkspaceModelDiagnostics({ roles }, { _, type, value -> span.event("workspace.$type", value) })

        lateinit var db: TimingDatabase
        lateinit var inbox: SessionInbox
        lateinit var sessions: NativeSessions
        lateinit var control: java.util.concurrent.ExecutorService

        val records = java.util.concurrent.ConcurrentHashMap<String, RequestRecord>()
        val systemPrompts = CopyOnWriteArrayList<Long>()
        val innerEntries = CopyOnWriteArrayList<Long>()
        val outerEntries = CopyOnWriteArrayList<Long>()
        val modelRequests = CopyOnWriteArrayList<Pair<Long, Long>>()
        val wire = CopyOnWriteArrayList<WireCapture>()
        val toolCalls = AtomicInteger(0)
        val bodyHashes = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<String>()
        val outputs = CopyOnWriteArrayList<String>()
        val sourceCounts = CopyOnWriteArrayList<Int>()
        val messageCounts = CopyOnWriteArrayList<Int>()
        val sampleRequestIndex = AtomicInteger(0)
        val requestRecordsByOrder = CopyOnWriteArrayList<RequestRecord>()

        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val bodyBuffer = Buffer()
            chain.request().body!!.writeTo(bodyBuffer)
            val bytes = bodyBuffer.readByteArray()
            wire.add(WireCapture(System.nanoTime(), bytes))
            bodyHashes.add(sha256(bytes))
            val requestJson = JSONObject(String(bytes, Charsets.UTF_8))
            val messages = requestJson.getJSONArray("messages")
            var hasToolResult = false
            for (i in 0 until messages.length()) {
                if (messages.getJSONObject(i).optString("role") == "tool") { hasToolResult = true; break }
            }
            val frames = StringBuilder()
            fun frame(delta: JSONObject, finish: String) {
                frames.append("data: ").append(JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
                    .put("delta", delta).put("finish_reason", finish)))).append("\n\n")
            }
            val call = sampleRequestIndex.getAndIncrement()
            if (call == 0) {
                frame(JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("index", 0).put("id", "call-1")
                    .put("function", JSONObject().put("name", "fixture_tool").put("arguments", "{}")))), "tool_calls")
            } else {
                frame(JSONObject().put("content", "synthetic reply " + call), "stop")
            }
            frames.append("data: [DONE]\n\n")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(frames.toString().toResponseBody("text/event-stream".toMediaType())).build()
        }.build()

        val rawGateway = CompletionsGateway(ModelHttp(httpClient, "http://fixture.invalid/v1", optionalKey = true))
        var trace = 0
        val gateway = DiagnosticChatGateway(object : ModelSessionGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) =
                rawGateway.stream(request, onEvent)
            override fun openModelSession(request: ChatRequest): ModelSession {
                val delegate = rawGateway.openModelSession(request)
                return object : ModelSession by delegate {
                    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                        val id = input.diagnosticRequestId.orEmpty()
                        val record = records[id] ?: RequestRecord(id).also { records[id] = it; requestRecordsByOrder.add(it) }
                        record.innerEntry = System.nanoTime()
                        innerEntries.add(record.innerEntry)
                        delegate.stream(input, emit)
                    }
                }
            }
        })

        val host = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession {
                val context = span
                val request = ChatRequest("fixture-key", "deepseek-flash", emptyList(), emptyList(),
                    modelPlugin = "deepseek", apiBase = "https://api.deepseek.com", diagnostic = context)
                val session = gateway.openModelSession(request)
                return object : ModelSession by session {
                    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                        val id = input.diagnosticRequestId.orEmpty()
                        val record = records.getOrPut(id) { RequestRecord(id).also { requestRecordsByOrder.add(it) } }
                        record.outerEntry = System.nanoTime()
                        outerEntries.add(record.outerEntry)
                        session.stream(input.copy(diagnostic = span), emit)
                        record.streamEnd = System.nanoTime()
                    }
                }
            }
            override fun tools(info: SessionInfo, cancellation: CancelSignal) = object : HarnessTools {
                override fun declarations() = listOf(ToolSpec("fixture_tool", "Synthetic tool", emptyList()))
                override fun execute(call: com.mindtravel.reduction.runtime.api.model.ToolCall, executionId: String, requestId: String): HarnessToolResult {
                    toolCalls.incrementAndGet()
                    return HarnessToolResult("fixture tool result", true)
                }
            }
            override fun systemPrompt(info: SessionInfo): String {
                systemPrompts.add(System.nanoTime())
                return "Synthetic system prompt"
            }
            override fun checkActive(info: SessionInfo) {}
            override fun recoverToolResult(info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? = null
            override fun observe(info: SessionInfo, type: String, data: JSONObject) {}
            override fun modelRequest(info: SessionInfo, input: ModelInput) {
                val id = input.diagnosticRequestId.orEmpty()
                val record = records.getOrPut(id) { RequestRecord(id).also { requestRecordsByOrder.add(it) } }
                messageCounts.add(input.messages.size)
                sourceCounts.add(input.diagnosticSources.length())
                record.modelRequestStart = System.nanoTime()
                diagnostics.modelRequest(info, input)
                record.modelRequestEnd = System.nanoTime()
                modelRequests.add(record.modelRequestStart to record.modelRequestEnd)
            }
        }

        init {
            sessionRoot.mkdirs()
            template.copyTo(sessionFile)
            db = TimingDatabase(JdbcSqliteDatabase(sessionFile))
            inbox = SessionInbox(db)
            control = Executors.newSingleThreadExecutor()
            // The benchmark measures building a request from the whole stored history.
            sessions = NativeSessions(inbox, host, control, context = {
                com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionContext.Whole })
            sessions.subscribe(object : com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener {
                override fun error(sessionId: String, failure: Throwable) { errors.add(failure.toString() + "\n" + failure.stackTraceToString()) }
                override fun output(sessionId: String, text: String) { outputs.add(text) }
            })
        }

        fun runSample() {
            val startRequest = requestRecordsByOrder.size
            wire.clear(); bodyHashes.clear(); sourceCounts.clear(); messageCounts.clear()
            innerEntries.clear(); outerEntries.clear(); systemPrompts.clear(); modelRequests.clear()
            sampleRequestIndex.set(0)
            val startupReadsStart = db.historyReads.size
            sessions.ensure(info).get(15, TimeUnit.SECONDS)
            val startupReads = db.historyReads.subList(startupReadsStart, db.historyReads.size).toList()
            historyReadStart = db.historyReads.size
            beginStepStart = db.beginSteps.size
            sessions.prompt(info.id, "turn-1", "First synthetic user request", DeliveryMode.Steer).get(15, TimeUnit.SECONDS)
            sessions.whenIdle(info.id).get(60, TimeUnit.SECONDS)
            sessions.prompt(info.id, "turn-2", "Second synthetic user request", DeliveryMode.Queue).get(15, TimeUnit.SECONDS)
            sessions.whenIdle(info.id).get(60, TimeUnit.SECONDS)
            val reads = db.historyReads.subList(historyReadStart, db.historyReads.size).toList()
            val begins = db.beginSteps.subList(beginStepStart, db.beginSteps.size).toList()
            val requestRecords = requestRecordsByOrder.subList(startRequest, requestRecordsByOrder.size).toList()
            check(requestRecords.size == 3) { "Expected 3 model requests, got ${requestRecords.size}; errors=$errors outputs=$outputs status=" + inbox.state(info.id, "turn-status") + " history=" + inbox.messages(info.id, SessionBox.history).size }
            check(reads.size == 3) { "Expected 3 history reads, got ${reads.size}" }
            check(wire.size == 3) { "Expected 3 wire captures, got ${wire.size}" }
            val rows = JSONArray()
            for (i in 0 until 3) {
                val sys = systemPrompts.getOrNull(i) ?: error("missing system prompt $i")
                val beginEnd = begins.getOrNull(i)?.ended ?: 0L
                val historyEnd = reads[i].ended
                val convertStart = maxOf(beginEnd, historyEnd)
                val rec = requestRecords[i]
                val wireAt = wire[i].at
                rows.put(JSONObject()
                    .put("request", i + 1)
                    .put("historyReadNs", reads[i].ended - reads[i].started)
                    .put("historyRows", reads[i].rows)
                    .put("convertNs", (sys - convertStart).coerceAtLeast(0))
                    .put("sourcesAndCopiesNs", (rec.modelRequestStart - sys).coerceAtLeast(0))
                    .put("modelRequestObservationNs", rec.modelRequestEnd - rec.modelRequestStart)
                    .put("diagnosticPrepareNs", (rec.innerEntry - rec.outerEntry).coerceAtLeast(0))
                    .put("preSendNs", (rec.innerEntry - sys).coerceAtLeast(0))
                    .put("serializeNs", (wireAt - rec.innerEntry).coerceAtLeast(0))
                    .put("messages", messageCounts[i])
                    .put("sources", sourceCounts[i])
                    .put("bodyBytes", wire[i].bytes.size)
                    .put("bodySha256", bodyHashes[i]))
            }
            samplesOut.put(JSONObject()
                .put("startupHistoryReadCount", startupReads.size)
                .put("startupHistoryRows", startupReads.fold(0) { total, read -> total + read.rows })
                .put("historyReadCount", reads.size)
                .put("historyRowsTotal", reads.fold(0) { total, read -> total + read.rows })
                .put("beginStepCount", begins.size)
                .put("turnCount", 2)
                .put("modelRequestCount", requestRecords.size)
                .put("requests", rows))
        }

        var historyReadStart = 0
        var beginStepStart = 0
        val samplesOut = JSONArray()

        override fun close() {
            sessions.close()
            control.shutdown()
            control.awaitTermination(15, TimeUnit.SECONDS)
            inbox.close()
            log.close()
        }
    }

    private fun seed(template: File) {
        val inbox = SessionInbox(JdbcSqliteDatabase(template))
        val info = SessionInfo("synthetic-master", "/synthetic/workspace", "Synthetic request build", SessionRole.orchestrator)
        inbox.ensure(info)
        val imageBytes = ByteArray(64 * 1024) { index -> (index * 31 + 7).toByte() }
        val imageBase64 = Base64.getEncoder().encodeToString(imageBytes)
        val text = "Synthetic history line " + "x".repeat(320)
        inbox.atomic {
            val count = 2000
            for (i in 0 until count) {
                val role = if (i % 2 == 0) "user" else "assistant"
                val images = if (role == "user" && i / 2 < 10) {
                    JSONArray().put(JSONObject().put("name", "synthetic-${i / 2}.png").put("mediaType", "image/png").put("base64", imageBase64))
                } else JSONArray()
                val message = JSONObject().put("role", role)
                    .put("content", text + " #" + i)
                    .put("toolCalls", JSONArray()).put("toolCallId", JSONObject.NULL).put("images", images)
                val source = JSONObject().put("kind", "dsh-superagent").put("form", "relay")
                check(inbox.append(info.id, SessionMessage("history-$i", message, source), SessionBox.history))
            }
        }
        inbox.close()
    }

    private fun expectedBodyHashes() = listOf(
        "336d3f69c6e4f0510278a700e85a5dfe7ec89b292141be21a30ce8a20b1c45ac",
        "e8e174f2e1ccdeee8c6e168ecf7212f856af96c73de8f14fff7d83628af35f11",
        "9c14d60371f943a7180b60e968f8c212ed49c2fbe69fb48717bd4b7180661399"
    )

    @Test fun syntheticTwoThousandTextAndTenImagesRequestBuild() {
        val template = File(folder.root, "template.sqlite")
        seed(template)
        val sampleCount = System.getProperty("s49.benchmark.samples")?.toIntOrNull() ?: 3
        val assertOptimized = System.getProperty("s49.benchmark.assertOptimized")?.toBooleanStrictOrNull() ?: true
        val all = JSONArray()
        for (sample in 0 until sampleCount) {
            val benchmark = BenchmarkSession(File(folder.root, "run-$sample"), template)
            try {
                benchmark.runSample()
                val row = benchmark.samplesOut.getJSONObject(0)
                val requests = row.getJSONArray("requests")
                assertEquals(3, requests.length())
                assertEquals(2000, row.getInt("startupHistoryRows"))
                if (assertOptimized) {
                    assertEquals(3, row.getInt("historyRowsTotal"))
                    assertEquals("only new history is read after ensure", listOf(0, 2, 1),
                        (0 until requests.length()).map { requests.getJSONObject(it).getInt("historyRows") })
                }
                assertEquals(listOf(2002, 2004, 2006),
                    (0 until requests.length()).map { requests.getJSONObject(it).getInt("messages") })
                assertEquals(listOf(2002, 2004, 2006),
                    (0 until requests.length()).map { requests.getJSONObject(it).getInt("sources") })
                assertEquals(expectedBodyHashes(),
                    (0 until requests.length()).map { requests.getJSONObject(it).getString("bodySha256") })
                all.put(row)
            } finally { benchmark.close() }
        }
        val output = JSONObject().put("workload", JSONObject().put("textMessages", 2000).put("images", 10)
            .put("imageBytes", 64 * 1024))
            .put("expectedBodyHashes", JSONArray(expectedBodyHashes()))
            .put("samples", all)
        val destination = File(System.getProperty("s49.benchmark.output")
            ?: "build/reports/s49-request-build/benchmark.json")
        destination.parentFile.mkdirs()
        destination.writeText(output.toString(2) + "\n")
        println(output.toString(2))
    }
}
