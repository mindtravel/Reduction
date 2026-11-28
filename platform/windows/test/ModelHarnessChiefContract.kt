package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.feature.chat.model.tools.CardReadTools
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.model.DeepSeekHttp
import com.mindtravel.reduction.model.chat.*
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Production Chief, real read tools/SQLite, and provider-facing HTTP bytes; no user data or real API. */
object ModelHarnessChiefContract {
    private data class Case(val name: String, val thinking: String? = null, val fault: String = "", val paging: Boolean = false)
    private fun step(event: String, state: String) = JSONObject().put("event", event).put("state", state)
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    @JvmStatic fun main(args: Array<String>) {
        val output = File(args.firstOrNull() ?: "build/reports/model-harness/chief-observed.json")
        output.parentFile.mkdirs()
        val root = Files.createTempDirectory("model-chief-contract-").toFile()
        val rows = JSONArray()
        try {
            for (case in listOf(Case("default-thinking-query-pages", paging = true),
                Case("enabled-thinking-query-pages", "enabled", paging = true),
                Case("disabled-thinking-query-pages", "disabled", paging = true),
                Case("missing-call-corrected", fault = "once"), Case("missing-call-rejected", fault = "always"),
                Case("unknown-call-rejected", fault = "unknown"), Case("duplicate-call-rejected", fault = "duplicate"),
                Case("invalid-json-rejected", fault = "json"), Case("truncated-call-rejected", fault = "truncated"))) {
                rows.put(runCatching { verify(case, File(root, case.name).apply { mkdir() }) }.getOrElse {
                    JSONObject().put("name", case.name).put("status", "failed").put("failure", it.stackTraceToString())
                })
            }
            val passed = (0 until rows.length()).all { rows.getJSONObject(it).getString("status") == "passed" }
            output.writeText(JSONObject().put("schema", 1).put("contract", "model-harness-chief")
                .put("status", if (passed) "passed" else "failed").put("scenarios", rows).toString(2))
            check(passed) { "Model/Harness Chief contract failed: ${output.absolutePath}" }
            println("PASS model/Harness Chief: ${rows.length()} real HTTP/SQLite query, correction and rejection scenarios")
        } finally { root.deleteRecursively() }
    }

    private fun verify(case: Case, folder: File): JSONObject {
        val cards = testCards(folder)
        val marker = "CARD_EVIDENCE_" + UUID.randomUUID().toString()
        val tail = "FILE_TAIL_" + UUID.randomUUID().toString()
        val hidden = "UNRELATED_" + UUID.randomUUID().toString()
        val id = cards.create("Boundary/visible", "<p>$marker</p>", "fixture lookup").value
        val other = cards.create("Boundary/hidden", hidden, "not in the authorized scope").value
        val before = cards.list().toString()
        val dispatched = AtomicInteger()
        val completedReads = AtomicInteger()
        val sessionsOpened = AtomicInteger()
        val sessionsClosed = AtomicInteger()
        val modelEvents = JSONArray()
        val sessionEvents = JSONArray()
        var awaitingMaterial = false
        var correctionCount = 0
        var accepted: JSONObject? = null
        val tools = CardReadTools(cards, mayRead = { it == "Boundary/visible" }).tools().map { actual ->
            object : ChatTool by actual {
                override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                    modelEvents.put(step("MA05", "Tools"))
                    dispatched.incrementAndGet()
                    return actual.executeWithOutcome(argumentsJson).also {
                        if (it.status == ToolExecution.Status.SUCCEEDED) completedReads.incrementAndGet()
                        modelEvents.put(step("MA11", "Ready"))
                    }
                }
            }
        }
        val reads = ChiefResponseTools.CardReads(ToolRegistry(tools))
        ProviderFixture(case, marker, tail, hidden, modelEvents).use { fixture ->
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .readTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    check(chain.request().url.host == "127.0.0.1") { "Fixture must never leave loopback" }
                    chain.proceed(chain.request())
                }.build()
            val actual = DeepSeekChatGateway(DeepSeekHttp(client, fixture.url))
            val gateway = object : ModelSessionGateway {
                override fun openModelSession(request: ChatRequest): ModelSession {
                    sessionsOpened.incrementAndGet()
                    modelEvents.put(step("MA01", "Ready"))
                    sessionEvents.put(step("MS01", "Active"))
                    val delegate = actual.openModelSession(request)
                    var rounds = 0
                    return object : ModelSession by delegate {
                        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                            if (rounds++ > 0) sessionEvents.put(step("MS04", "Active"))
                            val state = delegate.exportContinuation()?.payload
                            try {
                                delegate.stream(input, emit)
                                sessionEvents.put(step("MS02", "Active"))
                            } catch (error: Throwable) {
                                check(delegate.exportContinuation()?.payload == state) { "MS05 invalid response committed private state" }
                                sessionEvents.put(step("MS05", "Active"))
                                throw error
                            }
                        }
                        override fun close() {
                            sessionsClosed.incrementAndGet()
                            delegate.close()
                            sessionEvents.put(step("MS07", "Closed"))
                        }
                    }
                }
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = actual.stream(request, onEvent)
            }
            val fields = JSONObject().apply { case.thinking?.let { put("thinking", JSONObject().put("type", it)) } }
            val base = ChatRequest("fixture-key", "deepseek-flash", emptyList(), emptyList(), modelPlugin = "deepseek",
                apiBase = fixture.url, pluginOptions = ModelPluginOptions("deepseek", fields))
            val context = TicketContext(12)
            val input = JSONObject().put("query", "Boundary/visible").put("material",
                if (case.paging) context.text("file/0", "PAGE_HEAD " + "x".repeat(25) + tail) else tail)
            val error = runCatching {
                reads.use {
                    context.complete(input) { page ->
                        if (awaitingMaterial) {
                            check(page.toString().contains(tail)) { "MA11 production material paging omitted the tail" }
                            modelEvents.put(step("MA11", "Ready"))
                            awaitingMaterial = false
                        }
                        val submit: (JSONObject, Boolean) -> String = { content, canRead ->
                            if (content.has("requestedCorrection")) {
                                correctionCount++
                                modelEvents.put(step("MA07", "Ready"))
                            }
                            try {
                                ChiefResponseTools.request(gateway, base.copy(messages = listOf(
                                    ChatMessage(Role.SYSTEM, "Use authorized lookup results and submit a plan."),
                                    ChatMessage(Role.USER, content.toString()))), ChiefResponseTools.plan, canRead, reads) { plan ->
                                    modelEvents.put(step("MA05", "Tools"))
                                    val nodes = plan.getJSONArray("nodes")
                                    check(nodes.length() == 1)
                                    check(nodes.getJSONObject(0).getString("task") == "$marker $tail")
                                    accepted = JSONObject(plan.toString())
                                    modelEvents.put(step("MA13", "Accepted"))
                                }.also { reply ->
                                    if (TicketContext.pageRequest(reply) != null) {
                                        modelEvents.put(step("MA05", "Tools"))
                                        awaitingMaterial = true
                                    }
                                }
                            } catch (failure: ChiefSubmissionException) {
                                modelEvents.put(step("MA06", "Correction"))
                                throw failure
                            }
                        }
                        if (case.fault in setOf("", "once", "always"))
                            ChiefResponseTools.withCorrection(page, ChiefResponseTools.plan, true, submit = submit)
                        else submit(page, true)
                    }
                }
            }.exceptionOrNull()
            check(fixture.wireErrors.isEmpty()) { "MA03/MA04 provider rejected the actual request: ${fixture.wireErrors}" }
            val failed = case.fault in setOf("always", "unknown", "duplicate", "json", "truncated")
            if (failed) {
                check(error != null && accepted == null) { "Invalid output became an accepted plan" }
                check(dispatched.get() == 0 && completedReads.get() == 0) { "Invalid calls reached tools" }
                if (case.fault == "truncated") modelEvents.put(step("MA09", "Rejected"))
                else {
                    if (modelEvents.length() == 0 || modelEvents.getJSONObject(modelEvents.length() - 1).getString("state") != "Correction")
                        modelEvents.put(step("MA06", "Correction"))
                    modelEvents.put(step("MA08", "Rejected"))
                }
                check(fixture.requests.size == if (case.fault == "always") 2 else 1)
                check(correctionCount == if (case.fault == "always") 1 else 0)
            } else {
                check(error == null) { error!!.stackTraceToString() }
                check(accepted != null && dispatched.get() == 2 && completedReads.get() == 2)
                check(fixture.requests.size == if (case.paging || case.fault == "once") 4 else 3)
                check(correctionCount == if (case.fault == "once") 1 else 0)
            }
            check(sessionsOpened.get() == 1 && sessionsClosed.get() == 1) { "MS04/07 Chief stage must own one session" }
            val closedCount = sessionsClosed.get()
            reads.lifetime.close()
            check(sessionsClosed.get() == closedCount)
            sessionEvents.put(step("MS08", "Closed"))
            val requestsBefore = fixture.requests.size
            check(runCatching { ChiefResponseTools.request(gateway, base, ChiefResponseTools.plan, false, reads) }.isFailure)
            check(fixture.requests.size == requestsBefore && sessionsOpened.get() == 1)
            sessionEvents.put(step("MS09", "Closed"))
            check(cards.read(id) == "<p>$marker</p>" && cards.read(other) == hidden && cards.list().toString() == before)
            check(fixture.requests.none { it.toString().contains(hidden) }) { "Unrelated card leaked into model input" }
            return JSONObject().put("name", case.name).put("status", "passed").put("thinking", case.thinking ?: "default")
                .put("requestCount", fixture.requests.size).put("wire", JSONArray(fixture.requests))
                .put("corrections", correctionCount).put("accepted", accepted != null).put("toolsDispatched", dispatched.get())
                .put("successfulReads", completedReads.get()).put("storeUnchanged", true)
                .put("sessionsOpened", sessionsOpened.get()).put("sessionsClosed", sessionsClosed.get())
                .put("modelTrace", modelEvents).put("sessionTrace", sessionEvents)
                .putOpt("rejection", error?.javaClass?.simpleName)
        }
    }

    private class ProviderFixture(private val case: Case, private val marker: String, private val tail: String,
                                  private val hidden: String, private val modelEvents: JSONArray) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val wireErrors = CopyOnWriteArrayList<String>()
        private val reasoning = mutableMapOf<String, String>()
        private val executor = Executors.newSingleThreadExecutor()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url get() = "http://127.0.0.1:" + server.address.port
        init {
            server.executor = executor
            server.createContext("/chat/completions") { exchange ->
                var status = 200
                val result = runCatching {
                    check(exchange.requestMethod == "POST")
                    check(exchange.requestHeaders.getFirst("Authorization") == "Bearer fixture-key")
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    requests += JSONObject(body.toString())
                    validate(body)
                    modelEvents.put(step(if (body.getString("tool_choice") == "required") "MA03" else "MA04", "Awaiting"))
                    respond(body)
                }.getOrElse { error ->
                    status = 400
                    wireErrors += error.message ?: error.javaClass.simpleName
                    JSONObject().put("error", JSONObject().put("type", "invalid_request_error").put("message", error.message)).toString()
                }
                val bytes = result.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", if (status == 200) "text/event-stream" else "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }
        private fun validate(body: JSONObject) {
            check(body.getString("model") == "deepseek-flash" && body.getBoolean("stream"))
            val thinking = body.optJSONObject("thinking")?.getString("type") != "disabled"
            if (thinking && body.optString("tool_choice") == "required") error("Thinking mode does not support this tool_choice")
            check(body.getString("tool_choice") == if (thinking) "auto" else "required")
            if (case.thinking == null) check(!body.has("thinking")) else check(body.getJSONObject("thinking").getString("type") == case.thinking)
            check(!body.toString().contains(hidden))
            val messages = body.getJSONArray("messages")
            for (i in 0 until messages.length()) {
                val row = messages.getJSONObject(i)
                if (row.optString("role") != "assistant" || !row.has("tool_calls")) continue
                val calls = row.getJSONArray("tool_calls")
                for (j in 0 until calls.length()) {
                    val id = calls.getJSONObject(j).getString("id")
                    if (thinking) check(row.optString("reasoning_content") == reasoning[id]) { "Missing or wrong reasoning for $id" }
                    else check(!row.has("reasoning_content")) { "Disabled thinking must omit reasoning_content for $id" }
                }
            }
        }
        private fun respond(body: JSONObject): String {
            // Correct only after both real queries so the retry must retain their receipts and private state.
            if (case.fault == "always" || case.fault == "once" && requests.size == 3)
                return frame(JSONObject().put("content", "This text is not a plan."), "stop") + "data: [DONE]\n\n"
            if (case.fault == "unknown") return calls(body, listOf(Triple("bad", "destroy_card", "{}")))
            if (case.fault == "duplicate") return calls(body, listOf(
                Triple("same", "search_cards", "{\"query\":\"Boundary/visible\",\"summary\":\"lookup\"}"),
                Triple("same", "search_cards", "{\"query\":\"Boundary/visible\",\"summary\":\"lookup\"}")))
            if (case.fault == "json") return calls(body, listOf(Triple("bad-json", "search_cards", "{not-json")))
            if (case.fault == "truncated") return calls(body, listOf(Triple("partial", "search_cards",
                "{\"query\":\"Boundary/visible\",\"summary\":\"lookup\"}")), false)
            val messages = body.getJSONArray("messages")
            fun receipt(name: String): JSONObject? {
                val ids = mutableSetOf<String>()
                for (i in 0 until messages.length()) messages.getJSONObject(i).optJSONArray("tool_calls")?.let { calls ->
                    for (j in 0 until calls.length()) calls.getJSONObject(j).let {
                        if (it.getJSONObject("function").getString("name") == name) ids += it.getString("id")
                    }
                }
                return (0 until messages.length()).map(messages::getJSONObject).lastOrNull {
                    it.optString("role") == "tool" && it.optString("tool_call_id") in ids
                }?.let { JSONObject(it.getString("content")) }
            }
            val searched = receipt("search_cards")
            if (searched == null) return calls(body, listOf(Triple("lookup", "search_cards",
                JSONObject().put("query", "Boundary/visible").put("summary", "查找合成卡片").toString())))
            check(searched.getInt("total") == 1)
            val id = searched.getJSONArray("cards").getJSONObject(0).getString("id")
            val read = receipt("read_card")
            if (read == null) return calls(body, listOf(Triple("read", "read_card",
                JSONObject().put("card_ref", id).put("summary", "读取合成卡片").toString())))
            check(read.getString("status") == "found" && read.getString("text") == "<p>$marker</p>")
            check(read.getString("sha256") == digest("<p>$marker</p>"))
            val user = (0 until messages.length()).map(messages::getJSONObject).last { it.getString("role") == "user" }.getString("content")
            if (!user.contains(tail)) return calls(body, listOf(Triple("page", "read_material",
                JSONObject().put("ref", "file/0").put("offset", 0).put("notes", "read tail marker").toString())))
            val plan = JSONObject().put("nodes", JSONArray().put(JSONObject().put("title", "Verified fixture")
                .put("task", "$marker $tail").put("deliverables", JSONArray().put(JSONObject().put("kind", "text").put("subject", "fixture result")))))
            return calls(body, listOf(Triple("plan", "submit_plan", plan.toString())))
        }
        private fun calls(body: JSONObject, calls: List<Triple<String, String, String>>, done: Boolean = true): String {
            val state = "PRIVATE_SYNTHETIC_STATE_" + requests.size
            calls.forEach { reasoning[it.first] = state }
            val delta = JSONObject().put("tool_calls", JSONArray(calls.mapIndexed { index, call ->
                JSONObject().put("index", index).put("id", call.first).put("type", "function")
                    .put("function", JSONObject().put("name", call.second).put("arguments", call.third))
            }))
            val thought = if (body.optJSONObject("thinking")?.optString("type") == "disabled") ""
                else frame(JSONObject().put("reasoning_content", state))
            return thought + frame(delta, "tool_calls") + if (done) "data: [DONE]\n\n" else ""
        }
        private fun frame(delta: JSONObject, finish: String? = null) = "data: " + JSONObject().put("choices",
            JSONArray().put(JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL))) + "\n\n"
        override fun close() { server.stop(0); executor.shutdownNow(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }
}
