package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.model.adapters.chat.GptDotModelSession
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.chat.model.modelBinding
import com.mindtravel.reduction.runtime.chat.model.openModelSession

import com.mindtravel.reduction.plugin.model.routing.DeepSeekChatGateway

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefResponseTools
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.plugin.standard.cards.tools.CardReadTools
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ModelTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The production Chief driver, real isolated card tools, and independently strict loopback providers. */
object ModelHarnessChiefContract {
    private data class Case(val name: String, val thinking: String? = null, val fault: String = "",
                            val paging: Boolean = false, val provider: String = "deepseek", val extraQueries: Int = 0)
    private data class Call(val id: String, val name: String, val arguments: String) {
        fun json() = JSONObject().put("id", id).put("name", name).put("arguments", arguments)
    }
    private fun step(event: String, state: String) = JSONObject().put("event", event).put("state", state)
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    private fun rows(value: JSONArray) = (0 until value.length()).map(value::getJSONObject)

    @JvmStatic fun main(args: Array<String>) {
        val output = File(args.firstOrNull() ?: "build/reports/model-harness/chief-observed.json")
        output.parentFile.mkdirs()
        val root = Files.createTempDirectory("model-chief-contract-").toFile()
        val observations = JSONArray()
        try {
            val cases = listOf(
                Case("default-thinking-query-pages", paging = true),
                Case("unbounded-query-pages", paging = true, extraQueries = 28),
                Case("enabled-thinking-query-pages", "enabled", paging = true),
                Case("disabled-thinking-query-pages", "disabled", paging = true),
                Case("missing-call-corrected", fault = "once"),
                Case("missing-call-rejected", fault = "always"),
                Case("unknown-call-rejected", fault = "unknown"),
                Case("duplicate-call-rejected", fault = "duplicate"),
                Case("invalid-json-rejected", fault = "json"),
                Case("truncated-call-rejected", fault = "truncated"),
                Case("business-form-corrected", fault = "business"),
                Case("correction-budget-across-pages", fault = "budget", paging = true),
                Case("mixed-query-read-submission", fault = "mixed", paging = true),
                Case("dot-query-pages", paging = true, provider = "gpt-dot"),
                Case("dot-business-corrected", fault = "business", paging = true, provider = "gpt-dot"),
                Case("dot-invalid-schema-corrected", fault = "schema", paging = true, provider = "gpt-dot"))
            for (case in cases) observations.put(runCatching {
                verify(case, File(root, case.name).apply { mkdir() })
            }.getOrElse {
                JSONObject().put("name", case.name).put("status", "failed").put("failure", it.stackTraceToString())
            })
            val passed = rows(observations).all { it.getString("status") == "passed" }
            output.writeText(JSONObject().put("schema", 2).put("contract", "model-harness-chief")
                .put("status", if (passed) "passed" else "failed").put("scenarios", observations).toString(2))
            check(passed) { "Model/Harness Chief contract failed: ${output.absolutePath}" }
            println("PASS model/Harness Chief: ${observations.length()} real HTTP/SQLite and shared-driver scenarios")
        } finally { root.deleteRecursively() }
    }

    private fun verify(case: Case, folder: File): JSONObject {
        val cards = testCards(folder)
        val marker = "CARD_EVIDENCE_" + UUID.randomUUID()
        val tail = "FILE_TAIL_" + UUID.randomUUID()
        val rejection = "BUSINESS_REJECTION_" + UUID.randomUUID()
        val hidden = "UNRELATED_" + UUID.randomUUID()
        val material = "PAGE_HEAD " + "x".repeat(25) + tail
        val card = cards.create("Boundary/visible", "<p>$marker</p>", "fixture lookup").value
        val other = cards.create("Boundary/hidden", hidden, "not in the authorized scope").value
        val before = cards.list().toString()
        val dispatched = AtomicInteger()
        val successful = AtomicInteger()
        val materialLoads = AtomicInteger()
        val sessionsOpened = AtomicInteger()
        val sessionsClosed = AtomicInteger()
        val driverRequests = JSONArray()
        val driverEvents = JSONArray()
        val sessionEvents = JSONArray()
        val businessRejections = JSONArray()
        var accepted: JSONObject? = null
        val observer = object : HarnessHooks {
            override fun request(round: Int, attempt: Int, input: ModelInput) {
                driverRequests.put(JSONObject().put("requestIndex", driverRequests.length() + 1)
                    .put("round", round).put("attempt", attempt).put("requestId", input.diagnosticRequestId)
                    .put("requirement", input.requirement.name).put("messages", JSONArray(input.messages.map(ChatMessage::toJson)))
                    .put("tools", JSONArray(input.tools.map(ToolSpec::toJson))))
            }
            override fun event(type: String, round: Int, data: JSONObject) {
                driverEvents.put(JSONObject().put("event", type).put("round", round)
                    .put("requestIndex", driverRequests.length()).put("data", JSONObject(data.toString())))
            }
            override fun onToolFinished(call: ToolCall, durationMs: Long, result: HarnessToolResult) {
                driverEvents.put(JSONObject().put("event", "finished_tool").put("requestIndex", driverRequests.length())
                    .put("data", JSONObject().put("callId", call.id).put("name", call.name).put("result", result.text)
                        .put("succeeded", result.succeeded).putOpt("errorCode", result.errorCode)
                        .putOpt("completion", result.completion).putOpt("correction", result.correction?.message)))
            }
            override fun onCompleted(text: String) {
                driverEvents.put(JSONObject().put("event", "completed").put("requestIndex", driverRequests.length())
                    .put("data", JSONObject().put("text", text)))
            }
            override fun onFailed(message: String) {
                driverEvents.put(JSONObject().put("event", "failed").put("requestIndex", driverRequests.length())
                    .put("data", JSONObject().put("message", message)))
            }
        }
        val tools = CardReadTools({ cards }, mayRead = { it == "Boundary/visible" }).tools().map { actual ->
            object : ChatTool by actual {
                override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                    dispatched.incrementAndGet()
                    return actual.executeWithOutcome(argumentsJson).also {
                        if (it.status == ToolExecution.Status.SUCCEEDED) successful.incrementAndGet()
                    }
                }
            }
        }
        // Two query rounds are deliberately exhausted before a terminal form is accepted.
        val reads = ChiefResponseTools.BusinessTurn(ToolRegistry(tools), observer = observer)
        ProviderFixture(case, marker, tail, rejection, hidden).use { fixture ->
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .readTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    check(chain.request().url.host == "127.0.0.1") { "Fixture must never leave loopback" }
                    chain.proceed(chain.request())
                }.build()
            val deepSeek = DeepSeekChatGateway(DeepSeekHttp(client, fixture.url))
            val gateway = object : ModelSessionGateway {
                override fun openModelSession(request: ChatRequest): ModelSession {
                    sessionsOpened.incrementAndGet()
                    sessionEvents.put(step("MS01", "Active"))
                    val delegate = if (case.provider == "deepseek") deepSeek.openModelSession(request) else {
                        val transport: ModelTransport = { bytes, signal, _ -> fixture.post(bytes, signal) }
                        GptDotModelSession(modelBinding(request), transport, request.pluginOptions)
                    }
                    var rounds = 0
                    return object : ModelSession by delegate {
                        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                            if (rounds++ > 0) sessionEvents.put(step("MS04", "Active"))
                            val prior = delegate.exportContinuation()?.payload
                            try {
                                delegate.stream(input, emit)
                                sessionEvents.put(step("MS02", "Active"))
                            } catch (error: Throwable) {
                                check(delegate.exportContinuation()?.payload == prior) { "MS05 rejected response changed private state" }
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
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit): Unit =
                    error("Chief must use its bound session through the public Harness")
            }
            val fields = JSONObject().apply { case.thinking?.let { put("thinking", JSONObject().put("type", it)) } }
            val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(12)
            val source = if (case.paging) context.registerRange("file/0", material.length) { from, to ->
                materialLoads.incrementAndGet()
                material.substring(from, to)
            } else tail
            val pages = context.reading(JSONObject().put("query", "Boundary/visible").put("material", source), structuredRead = true)
            val base = ChatRequest("fixture-key", if (case.provider == "deepseek") "deepseek-flash" else "fixture-responses",
                listOf(ChatMessage(Role.SYSTEM, "Use authorized lookup results and submit a plan."),
                    ChatMessage(Role.USER, pages.prompt().toString())), emptyList(),
                modelPlugin = case.provider, apiBase = fixture.url, pluginOptions = ModelPluginOptions(case.provider, fields))
            val limit = if (case.fault in setOf("unknown", "duplicate", "json", "truncated")) 0 else 1
            val error = runCatching {
                reads.use {
                    val reply = ChiefResponseTools.request(gateway, base, ChiefResponseTools.plan, pages.canRead, reads,
                        materials = pages, correctionLimit = limit) { plan ->
                        val nodes = plan.getJSONArray("nodes")
                        require(nodes.length() == 1)
                        val task = nodes.getJSONObject(0).getString("task")
                        if (task.startsWith("REJECT:")) {
                            businessRejections.put(JSONObject().put("requestIndex", driverRequests.length())
                                .put("plan", JSONObject(plan.toString())).put("message", rejection))
                            throw IllegalArgumentException(rejection)
                        }
                        require(task == "$marker $tail") { "Final plan omitted actual material or card evidence" }
                        accepted = JSONObject(plan.toString())
                    }
                    check(accepted != null && JSONObject(reply).similar(accepted))
                }
            }.exceptionOrNull()
            check(fixture.wireErrors.isEmpty()) { "Provider rejected actual bytes: ${fixture.wireErrors}" }
            val failed = case.fault in setOf("always", "unknown", "duplicate", "json", "truncated", "budget")
            check((error != null) == failed && (accepted == null) == failed)
            if (case.fault == "truncated") check((error as? ModelFailure)?.kind == ModelFailureKind.INCOMPLETE)
            val corrections = rows(driverEvents).count { it.getString("event") == "correction" }
            val expectedCorrections = if (case.fault in setOf("once", "always", "business", "budget", "schema")) 1 else 0
            check(corrections == expectedCorrections)
            val expectedRequests = case.extraQueries + when {
                case.fault in setOf("unknown", "duplicate", "json", "truncated") -> 1
                case.fault == "always" -> 2
                case.fault in setOf("budget", "schema") || case.provider == "gpt-dot" && case.fault == "business" -> 5
                else -> 4
            }
            check(fixture.requests.size == expectedRequests) { "Unexpected inference count: ${fixture.requests.size}" }
            check(driverRequests.length() == fixture.requests.size) { "An HTTP inference bypassed the public driver observer" }
            val expectedTools = if (case.fault in setOf("always", "unknown", "duplicate", "json", "truncated")) 0 else 2 + case.extraQueries
            check(dispatched.get() == expectedTools && successful.get() == expectedTools)
            check(materialLoads.get() == if (case.paging && expectedTools > 0) 1 else 0)
            if (expectedTools > 0) {
                check(rows(driverRequests.getJSONObject(driverRequests.length() - 1).getJSONArray("tools"))
                    .count { it.getJSONObject("function").getString("name") in setOf("search_cards", "read_card") } == 2)
            }
            check(businessRejections.length() == when (case.fault) { "business" -> 1; "budget" -> 2; else -> 0 })
            check(sessionsOpened.get() == 1 && sessionsClosed.get() == 1)
            reads.close()
            check(sessionsClosed.get() == 1)
            sessionEvents.put(step("MS08", "Closed"))
            val requestsBefore = fixture.requests.size
            check(runCatching { ChiefResponseTools.request(gateway, base, ChiefResponseTools.plan, false, reads) }.isFailure)
            check(fixture.requests.size == requestsBefore && sessionsOpened.get() == 1)
            sessionEvents.put(step("MS09", "Closed"))
            check(cards.read(card) == "<p>$marker</p>" && cards.read(other) == hidden && cards.list().toString() == before)
            check(fixture.requests.none { it.toString().contains(hidden) })
            if (case.provider == "gpt-dot") {
                check(fixture.cleanup.size == if (case.fault == "schema") 2 else 1)
                check(!fixture.hasPendingLease())
            }
            val modelEvents = JSONArray().put(step("MA01", "Ready"))
            for ((index, request) in fixture.requests.withIndex()) {
                modelEvents.put(step(if (request.optString("tool_choice") == "required") "MA03" else "MA04", "Awaiting"))
                val events = rows(driverEvents).filter { it.getInt("requestIndex") == index + 1 }
                when {
                    events.any { it.getString("event") == "correction" } ->
                        modelEvents.put(step("MA06", "Correction")).put(step("MA07", "Ready"))
                    index == fixture.requests.lastIndex && error != null -> {
                        if (case.fault == "truncated") modelEvents.put(step("MA09", "Rejected"))
                        else modelEvents.put(step("MA06", "Correction")).put(step("MA08", "Rejected"))
                    }
                    index == fixture.requests.lastIndex ->
                        modelEvents.put(step("MA05", "Tools")).put(step("MA13", "Accepted"))
                    else -> modelEvents.put(step("MA05", "Tools")).put(step("MA11", "Ready"))
                }
            }
            return JSONObject().put("name", case.name).put("status", "passed").put("provider", case.provider)
                .put("thinking", case.thinking ?: "default").put("materialTail", tail).put("cardMarker", marker)
                .put("materialSha256", digest(material)).put("rejectionMarker", rejection)
                .put("requestCount", fixture.requests.size).put("wire", JSONArray(fixture.requests))
                .put("cleanupWire", JSONArray(fixture.cleanup)).put("timeline", JSONArray(fixture.timeline))
                .put("emittedCalls", JSONArray(fixture.emitted)).put("driverRequests", driverRequests).put("driverEvents", driverEvents)
                .put("corrections", corrections).put("businessRejections", businessRejections)
                .put("accepted", accepted != null).putOpt("acceptedPlan", accepted)
                .put("toolsDispatched", dispatched.get()).put("successfulReads", successful.get()).put("materialLoads", materialLoads.get())
                .put("queryDeclarationsRetained", rows(driverRequests.getJSONObject(driverRequests.length() - 1).getJSONArray("tools"))
                    .count { it.getJSONObject("function").getString("name") in setOf("search_cards", "read_card") } == 2).put("storeUnchanged", true)
                .put("sessionsOpened", sessionsOpened.get()).put("sessionsClosed", sessionsClosed.get())
                .put("modelTrace", modelEvents).put("sessionTrace", sessionEvents).putOpt("rejection", error?.javaClass?.simpleName)
        }
    }

    private class ProviderFixture(private val case: Case, private val marker: String, private val tail: String,
                                  private val rejection: String, private val hidden: String) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val cleanup = CopyOnWriteArrayList<JSONObject>()
        val timeline = CopyOnWriteArrayList<JSONObject>()
        val emitted = CopyOnWriteArrayList<JSONObject>()
        val wireErrors = CopyOnWriteArrayList<String>()
        private val known = linkedMapOf<String, Call>()
        private val reasoning = mutableMapOf<String, String>()
        private var pending = emptyList<Call>()
        private var lease: String? = null
        private val executor = Executors.newSingleThreadExecutor()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url get() = "http://127.0.0.1:" + server.address.port
        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                var status = 200
                val body = JSONObject(exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() })
                val release = body.has("dots_release_tool_lease")
                val event = JSONObject().put("seq", timeline.size + 1).put("kind", if (release) "release" else "model")
                    .put("path", exchange.requestURI.path).put("body", JSONObject(body.toString()))
                timeline += event
                val result = runCatching {
                    check(exchange.requestMethod == "POST")
                    check(exchange.requestHeaders.getFirst("Authorization") == "Bearer fixture-key")
                    check(exchange.requestURI.path == if (case.provider == "deepseek") "/chat/completions" else "/responses")
                    if (release) {
                        cleanup += JSONObject(body.toString())
                        check(case.provider == "gpt-dot" && lease == body.getString("dots_release_tool_lease"))
                        check(pending.isNotEmpty()) { "Release must retire a real pending remote RPC" }
                        pending = emptyList(); lease = null
                        "{}"
                    } else {
                        requests += JSONObject(body.toString())
                        event.put("requestIndex", requests.size)
                        validate(body)
                        respond(body)
                    }
                }.getOrElse { error ->
                    status = 400
                    wireErrors += error.message ?: error.javaClass.simpleName
                    JSONObject().put("error", JSONObject().put("type", "invalid_request_error").put("message", error.message)).toString()
                }
                event.put("status", status).put("response", result)
                val bytes = result.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", if (status == 200 && !release) "text/event-stream" else "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            server.start()
        }
        fun post(bytes: ByteArray, signal: com.mindtravel.reduction.runtime.api.CancelSignal): ModelTransportResponse {
            signal.ensureActive()
            val connection = URI(url + "/responses").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 3000; connection.readTimeout = 5000; connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer fixture-key")
            connection.setRequestProperty("Content-Type", "application/json")
            try {
                connection.outputStream.use { it.write(bytes) }
                val status = connection.responseCode
                val text = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                signal.ensureActive()
                return ModelTransportResponse(status, connection.headerFields.filterKeys { it != null }.mapKeys { it.key!! }, text)
            } finally { connection.disconnect() }
        }
        fun hasPendingLease() = lease != null || pending.isNotEmpty()
        private fun inputCalls(body: JSONObject): List<Call> = if (case.provider == "deepseek") {
            rows(body.getJSONArray("messages")).flatMap { message ->
                message.optJSONArray("tool_calls")?.let(::rows).orEmpty().map { call ->
                    val function = call.getJSONObject("function")
                    Call(call.getString("id"), function.getString("name"), function.getString("arguments"))
                }
            }
        } else rows(body.getJSONArray("input")).filter { it.optString("type") == "function_call" }
            .map { Call(it.getString("call_id"), it.getString("name"), it.getString("arguments")) }
        private fun outputs(body: JSONObject): Map<String, String> {
            val pairs = if (case.provider == "deepseek") rows(body.getJSONArray("messages"))
                .filter { it.optString("role") == "tool" }.map { it.getString("tool_call_id") to it.getString("content") }
            else rows(body.getJSONArray("input")).filter { it.optString("type") == "function_call_output" }
                .map { it.getString("call_id") to it.getString("output") }
            check(pairs.map { it.first }.distinct().size == pairs.size) { "Duplicate receipts in one input" }
            return pairs.toMap()
        }
        private fun validate(body: JSONObject) {
            check(body.getBoolean("stream") && !body.toString().contains(hidden))
            if (case.provider == "deepseek") {
                check(body.getString("model") == "deepseek-flash")
                val thinking = body.optJSONObject("thinking")?.optString("type") != "disabled"
                check(body.getString("tool_choice") == if (thinking) "auto" else "required") {
                    "Thinking mode does not support forced tool_choice"
                }
                if (case.thinking == null) check(!body.has("thinking"))
                else check(body.getJSONObject("thinking").getString("type") == case.thinking)
                for (message in rows(body.getJSONArray("messages"))) {
                    for (call in message.optJSONArray("tool_calls")?.let(::rows).orEmpty()) {
                        if (case.thinking != "disabled") check(message.optString("reasoning_content") == reasoning[call.getString("id")])
                        else check(!message.has("reasoning_content"))
                    }
                }
            } else {
                check(body.getString("model") == "fixture-responses" && body.getString("tool_choice") == "required")
                check(rows(body.getJSONArray("input")).filter { it.has("role") }.all { it.optString("type") == "message" }) {
                    "Every Responses role item requires type:message"
                }
                val incoming = body.getJSONObject("metadata").getString("dots_tool_lease")
                check(incoming.isNotBlank())
                if (lease == null) lease = incoming else check(lease == incoming) { "Pending RPC lease changed without release" }
                check(rows(body.getJSONArray("input")).none { it.optString("call_id") == "bad-schema" }) {
                    "A rejected candidate must never be replayed or given a fake receipt"
                }
            }
            val calls = inputCalls(body)
            val receipts = outputs(body)
            for (call in calls) check(known[call.id] == call) { "Assistant call identity changed: ${call.id}" }
            check(calls.map { it.id }.distinct().size == calls.size)
            check(receipts.keys == calls.map { it.id }.toSet()) { "Every historical call needs exactly its own receipt" }
            for (call in pending) check(calls.contains(call) && receipts.containsKey(call.id)) {
                "Pending RPC ${call.id} was not answered by a matching function-call result"
            }
            pending = emptyList()
        }
        private fun plan(task: String) = JSONObject().put("nodes", JSONArray().put(JSONObject().put("title", "Verified fixture")
            .put("task", task).put("deliverables", JSONArray().put(JSONObject().put("kind", "text").put("subject", "fixture result"))))).toString()
        private fun respond(body: JSONObject): String {
            val number = requests.size
            if (case.fault == "always" || case.fault == "once" && number == 3) return reply(body, emptyList(), "This text is not a plan.")
            if (case.fault == "unknown") return reply(body, listOf(Call("bad", "destroy_card", "{}")))
            if (case.fault == "duplicate") return reply(body, List(2) { Call("same", "search_cards", """{"query":"Boundary/visible","summary":"lookup"}""") })
            if (case.fault == "json") return reply(body, listOf(Call("bad-json", "search_cards", "{not-json")))
            if (case.fault == "truncated") return reply(body, listOf(Call("partial", "search_cards",
                """{"query":"Boundary/visible","summary":"lookup"}""")), done = false)
            if (case.fault == "schema" && number == 1)
                return reply(body, listOf(Call("bad-schema", "read_material", """{"ref":"file/0","offset":"invalid"}""")))
            val results = outputs(body)
            fun receipt(id: String) = results[id]?.let(::JSONObject)
            if (case.fault == "mixed" && number == 1) return reply(body, listOf(
                Call("lookup", "search_cards", """{"query":"Boundary/visible","summary":"lookup"}"""),
                Call("deferred-page", "read_material", """{"ref":"file/0","offset":0}"""),
                Call("deferred-plan", "submit_plan", plan("DEFERRED_MUST_NOT_VALIDATE"))))
            if (case.fault == "mixed") for (id in listOf("deferred-page", "deferred-plan")) {
                val deferred = checkNotNull(receipt(id))
                check(deferred.getString("status") == "deferred" && !deferred.has("page") && !deferred.has("nodes"))
            }
            val searched = receipt("lookup") ?: return reply(body, listOf(Call("lookup", "search_cards",
                """{"query":"Boundary/visible","summary":"lookup"}""")))
            check(searched.getInt("total") == 1)
            val card = searched.getJSONArray("cards").getJSONObject(0).getString("id")
            val read = receipt("read") ?: return reply(body, listOf(Call("read", "read_card",
                JSONObject().put("card_ref", card).put("summary", "read fixture").toString())))
            check(read.getString("status") == "found" && read.getString("text") == "<p>$marker</p>")
            check(read.getString("sha256") == digest("<p>$marker</p>"))
            for (index in 1..case.extraQueries) {
                val id = "continued-query-" + index
                val actual = receipt(id) ?: return reply(body, listOf(Call(id, "search_cards",
                    """{"query":"Boundary/visible","summary":"continued lookup"}""")))
                check(actual.getInt("total") == 1)
                check(actual.getJSONArray("cards").getJSONObject(0).getString("id") == card)
            }
            if (case.fault == "budget" && number == 3)
                return reply(body, listOf(Call("rejected-plan-1", "submit_plan", plan("REJECT:1"))))
            if (case.fault == "budget" || case.fault == "business" && receipt("rejected-plan-1") != null) {
                val rejected = checkNotNull(receipt("rejected-plan-1"))
                check(rejected.getString("status") == "error" && rejected.getString("message").contains(rejection))
            }
            if (case.paging) {
                val page = receipt("page") ?: return reply(body, listOf(Call("page", "read_material",
                    """{"ref":"file/0","offset":0,"notes":"read actual tail"}""")))
                check(page.getString("status") == "ok")
                check(page.getJSONObject("page").getString("ref") == "file/0")
                check(page.getJSONObject("page").getString("text").contains(tail))
            }
            if (case.fault == "budget") {
                check(number == 5) { "Correction budget reset after a material page" }
                return reply(body, listOf(Call("rejected-plan-2", "submit_plan", plan("REJECT:2"))))
            }
            if (case.fault == "business" && receipt("rejected-plan-1") == null)
                return reply(body, listOf(Call("rejected-plan-1", "submit_plan", plan("REJECT:1"))))
            return reply(body, listOf(Call("final-plan", "submit_plan", plan("$marker $tail"))))
        }
        private fun reply(body: JSONObject, calls: List<Call>, content: String = "", done: Boolean = true): String {
            val number = requests.size
            val state = "PRIVATE_SYNTHETIC_STATE_$number"
            calls.forEach { call ->
                known[call.id] = call; reasoning[call.id] = state
                emitted += call.json().put("requestIndex", number)
            }
            pending = calls
            if (case.provider == "gpt-dot") {
                val response = JSONObject().put("id", "fixture-response-$number").put("status", "completed")
                    .put("metadata", JSONObject().put("dots_tool_lease", body.getJSONObject("metadata").getString("dots_tool_lease")))
                    .put("output", JSONArray(calls.map { call ->
                        JSONObject().put("type", "function_call").put("call_id", call.id).put("name", call.name).put("arguments", call.arguments)
                    }))
                return "data: " + JSONObject().put("type", "response.completed").put("response", response) + "\n\n"
            }
            val reasoningFrame = if (case.thinking == "disabled" || calls.isEmpty()) "" else frame(JSONObject().put("reasoning_content", state))
            val delta = if (calls.isEmpty()) JSONObject().put("content", content) else JSONObject().put("tool_calls",
                JSONArray(calls.mapIndexed { index, call -> JSONObject().put("index", index).put("id", call.id).put("type", "function")
                    .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)) }))
            return reasoningFrame + frame(delta, if (calls.isEmpty()) "stop" else "tool_calls") + if (done) "data: [DONE]\n\n" else ""
        }
        private fun frame(delta: JSONObject, finish: String? = null) = "data: " + JSONObject().put("choices",
            JSONArray().put(JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL))) + "\n\n"
        override fun close() { server.stop(0); executor.shutdownNow(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }
}

