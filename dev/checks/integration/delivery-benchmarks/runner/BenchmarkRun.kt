package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** What the workspace said about its tickets at one moment. */
internal data class TicketSighting(
    val project: String, val state: String, val preview: String, val turnStatus: String,
    val lastError: String, val ticketsTotal: Int, val endedReason: String, val ticketId: String = "",
)

internal data class DiagnosticDigest(
    val assistantCalls: Int, val orchestratorCalls: Int, val workerCalls: Int, val subagentCalls: Int,
    val invalidModelOutputs: Int, val emptyCompletions: Int,
    val lastInvalidReason: String,
    val toolCalls: Map<String, Int>, val interesting: List<JSONObject>,
)

internal class DeliveryRun(
    private val chain: BenchmarkChain,
    private val run: BenchmarkRunDirectory,
    private val timeoutMillis: Long,
    /** One wait gets this long: a stopped ticket that never reports again ends the run. */
    private val turnTimeoutMillis: Long,
    /** Who this case's user is and what they want; the simulated user answers questions from it. */
    private val persona: String = "",
    private val request: String = "",
    /** What the simulated user says when the latest report is a stop waiting for confirmation. */
    private val questionReply: String = "",
) {
    /** Every question the product put to the user; a case that needs none is the better result. */
    val questions = mutableListOf<String>()
    /** Every "继续" the benchmark sent into a stopped ticket, with its push number. */
    val stopPushes = mutableListOf<String>()
    /** How many times the ticket was pushed before another stop ended the run. */
    var stoppedAfterPushes: Int? = null
        private set
    /** A stopped ticket that produced nothing within the turn budget; the run ends undelivered. */
    var stopStalled: StopStallRecord? = null
        private set
    /** Both kinds of user contact as the verdict counts them. */
    val userPrompts: List<String> get() = questions + stopPushes
    private val answeredVersions = mutableSetOf<String>()
    private var lastUserNs = System.nanoTime()
    private var conversationCheckedNs = 0L
    private val stopStall = StopStall(TimeUnit.MILLISECONDS.toNanos(turnTimeoutMillis))
    private var lastReportKey: String? = null

    /**
     * A stopped report that names no registered question is answered as the same simulated user:
     * the smallest push, "继续", through the conversation a person would type into. The run ends
     * once the same ticket stops again after [MAX_QUESTIONS] pushes.
     */
    private val stopPrompter: StopPrompter? =
        if (persona.isBlank() || questionReply.isBlank()) null else StopPrompter(
            reply = questionReply,
            maxPerTicket = MAX_QUESTIONS,
            send = { chain.submitText(it) },
            onPush = { report, push ->
                stopPushes.add("第${push}次推动：${report.summary.ifBlank { questionReply }}")
                run.trace(StopReports.trace(report, questionReply, push, elapsedMs()))
                lastUserNs = System.nanoTime()
                lastReportKey = report.key
                stopStall.pushed(push)
            },
            onExhausted = { push ->
                stoppedAfterPushes = push
                run.trace(JSONObject().put("source", "user").put("elapsedMs", elapsedMs())
                    .put("note", "第${push}次推动后工单仍停问，结束"))
            },
        )

    /**
     * The case is fixed, so its user is too: a question is answered by the model playing that
     * user, through the same entry a person would use, at most [MAX_QUESTIONS] times. A paused piece of work is answered in the inbox; a question
     * the assistant asks instead of starting work is answered with a new message.
     */
    private fun simulatedAnswer(question: String): String? =
        if (persona.isBlank() || questions.size > MAX_QUESTIONS) null else chain.askSimulatedUser(persona, request, question)

    private fun answerAsTheUser() {
        val pending = runCatching { chain.taskHarness.questions() }.getOrNull() ?: return
        for (index in 0 until pending.length()) {
            val question = pending.getJSONObject(index)
            if (!answeredVersions.add(question.optString("version"))) continue
            questions.add(question.optString("text"))
            val answer = simulatedAnswer(questions.last())
            run.trace(JSONObject().put("source", "user").put("elapsedMs", elapsedMs()).put("asked", question.optString("text").take(400))
                .put("answered", answer ?: JSONObject.NULL).put("where", "inbox"))
            if (answer != null) runCatching {
                chain.taskHarness.answer(JSONObject(question.toString()).put("decision", "input").put("note", answer), "")
            }.onFailure { run.trace(JSONObject().put("source", "user").put("elapsedMs", elapsedMs()).put("note", "answer refused: $it")) }
            lastUserNs = System.nanoTime()
            stopStall.progress()
        }
        val quiet = System.nanoTime() - lastUserNs > TimeUnit.SECONDS.toNanos(30)
        if (sightings.any { it.ticketsTotal > 0 } || !quiet || System.nanoTime() - conversationCheckedNs < TimeUnit.SECONDS.toNanos(10)) return
        conversationCheckedNs = System.nanoTime()
        val last = runCatching { chain.savedConversation().lastOrNull() }.getOrNull() ?: return
        if (last.role != "assistant" || !answeredVersions.add("conversation:" + last.id)) return
        questions.add(last.content)
        val answer = simulatedAnswer(questions.last())
        run.trace(JSONObject().put("source", "user").put("elapsedMs", elapsedMs()).put("asked", last.content.take(400))
            .put("answered", answer ?: JSONObject.NULL).put("where", "conversation"))
        if (answer != null && chain.submitText(answer)) {
            lastUserNs = System.nanoTime()
            stopStall.progress()
        }
    }

    /** The product kept asking; the run was ended without a result. */
    var askedTooOften = false
        private set
    val sightings = mutableListOf<TicketSighting>()
    private var lastSignature = ""
    var deliveredAt: Long? = null
    var finishedAt: Long? = null

    /** When the ticket first reached an end state. A result posted afterwards is the delivery. */
    var terminalAtNs: Long? = null
    /** A visible decline is a result too: the run is over even though no ticket exists. */
    var declinedText: String? = null

    /**
     * Polls the real host. The run is delivered when the ticket has ended and something reached the
     * user's conversation after that moment; an acknowledgement sent before the end does not count.
     */
    fun wait(): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var lastDeliveryCount = 0
        while (System.nanoTime() < deadline) {
            chain.wake()
            answerAsTheUser()
            // A user asked more often than this has not been served; waiting out the limit hides that.
            if (questions.size > MAX_QUESTIONS) {
                run.trace(JSONObject().put("source", "user").put("elapsedMs", elapsedMs())
                    .put("note", "asked ${questions.size} times; the run ends undelivered"))
                askedTooOften = true
                finishedAt = System.nanoTime(); return false
            }
            val now = sighting()
            if (now != null) {
                val signature = "${now.project}|${now.state}|${now.turnStatus}|${now.ticketsTotal}|${now.endedReason}"
                if (signature != lastSignature) {
                    lastSignature = signature
                    stopStall.progress()
                    run.trace(JSONObject().put("source", "workspace").put("elapsedMs", elapsedMs())
                        .put("project", now.project).put("state", now.state).put("preview", now.preview.take(400))
                        .put("workerTurnStatus", now.turnStatus).put("lastError", now.lastError.take(400))
                        .put("ticketsTotal", now.ticketsTotal).put("endedReason", now.endedReason)
                        .put("deliveries", chain.deliveriesSoFar().size))
                    sightings.add(now)
                }
                // Work waiting on the user has not ended: what it says then is a question, not a delivery.
                if (now.state in TERMINAL) {
                    if (terminalAtNs == null) terminalAtNs = System.nanoTime()
                } else terminalAtNs = null
                val report = latestStopReport(now)
                if (report != null && report.key != lastReportKey) {
                    lastReportKey = report.key
                    stopStall.progress()
                }
                if (waitingOnUser(now, report)) stopStall.waiting() else stopStall.clear()
                stopPrompter?.observe(now.ticketId, now.state)
                stopPrompter?.consider(report)
                // The user pushed "继续", then the worker said nothing new: end here, not at the
                // run budget. This is the path that used to hang until a person stopped it.
                if (stopStall.expired() && stopPrompter?.exhaustedAfter == null) {
                    stopStalled = stopStall.record(now.state, report)
                    run.trace(JSONObject().put("source", "timeout").put("phase", "停问推动")
                        .put("ticketStates", now.state).put("pushes", stopStalled!!.pushes)
                        .put("lastReport", stopStalled!!.report?.summary?.take(400) ?: JSONObject.NULL)
                        .put("elapsedMs", elapsedMs()))
                    finishedAt = System.nanoTime()
                    return false
                }
            }
            val count = chain.deliveriesSoFar().size
            if (count != lastDeliveryCount) {
                lastDeliveryCount = count
                stopStall.progress()
                run.trace(JSONObject().put("source", "conversation").put("elapsedMs", elapsedMs())
                    .put("deliveries", count).put("note", "message reached the desktop conversation"))
            }
            chain.deliveriesSoFar().firstOrNull { it.text.startsWith("未受理") }?.let { refused ->
                declinedText = refused.text
                finishedAt = System.nanoTime()
                return false
            }
            // The ticket stopped again after every allowed push; waiting longer only hides that.
            if (stopPrompter?.exhaustedAfter != null) { finishedAt = System.nanoTime(); return false }
            val sinceTerminal = terminalAtNs?.let { chain.deliveriesSince(it) }.orEmpty()
            if (sinceTerminal.isNotEmpty()) {
                deliveredAt = sinceTerminal.first().atNs
                stopStall.clear()
                finishedAt = System.nanoTime()
                return true
            }
            // A request a workspace takes shows a ticket within seconds. With none after three
            // minutes the assistant answered by itself (usually a question back), and nothing more
            // will happen; waiting out the whole limit only hides when the run went wrong.
            if (sightings.none { it.ticketsTotal > 0 } && System.nanoTime() - lastUserNs > TimeUnit.MINUTES.toNanos(3)) {
                run.trace(JSONObject().put("source", "workspace").put("elapsedMs", elapsedMs())
                    .put("note", "no workspace took the request within 3 minutes"))
                finishedAt = System.nanoTime(); return false
            }
            val graceOver = terminalAtNs != null && System.nanoTime() - terminalAtNs!! > TimeUnit.SECONDS.toNanos(90)
            if (graceOver) { finishedAt = System.nanoTime(); return false }
            Thread.sleep(2000)
        }
        finishedAt = System.nanoTime()
        return false
    }

    /**
     * A workspace case ends in personal: the asked workspace hands material over and personal
     * writes the card as a second piece of work. Waits for that card, or for personal to end
     * without one, within what is left of the limit.
     */
    fun waitForCard(hasCard: () -> Boolean, personal: String): Boolean {
        val deadline = startedNs + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val began = System.nanoTime()
        var endedAt: Long? = null
        var last = ""
        while (System.nanoTime() < deadline) {
            if (hasCard()) return true
            chain.wake()
            answerAsTheUser()
            if (questions.size > MAX_QUESTIONS) { askedTooOften = true; return hasCard() }
            val ticket = runCatching { chain.read(personal).optJSONArray("tickets")?.optJSONObject(0) }.getOrNull()
            val state = ticket?.optString("state") ?: "no-ticket"
            if (state != last) {
                last = state
                stopStall.progress()
                run.trace(JSONObject().put("source", "workspace").put("elapsedMs", elapsedMs()).put("project", personal).put("state", state))
            }
            if (ticket == null && System.nanoTime() - began > TimeUnit.MINUTES.toNanos(3)) return false
            ticket?.optString("ticket_id")?.takeIf(String::isNotBlank)?.let { ticketId ->
                stopPrompter?.observe(ticketId, state)
                val detail = runCatching { chain.read(personal, "ticket/$ticketId") }.getOrNull()
                val report = detail?.let(StopReports::from)
                    ?: StopReports.fromCompact(ticketId, state,
                        detail?.optString("text")?.takeIf(String::isNotBlank) ?: ticket.optString("preview"))
                if (report.key != lastReportKey) {
                    lastReportKey = report.key
                    stopStall.progress()
                }
                if (state.startsWith("person/") || state.substringAfterLast('/') in setOf("blocked", "failed") ||
                    StopReports.waitsForUser(report)) stopStall.waiting() else stopStall.clear()
                stopPrompter?.consider(report)
                if (stopPrompter?.exhaustedAfter != null) return hasCard()
                if (stopStall.expired()) {
                    stopStalled = stopStall.record(state, report)
                    run.trace(JSONObject().put("source", "timeout").put("phase", "停问推动")
                        .put("ticketStates", state).put("pushes", stopStalled!!.pushes)
                        .put("lastReport", stopStalled!!.report?.summary?.take(400) ?: JSONObject.NULL)
                        .put("elapsedMs", elapsedMs()))
                    return hasCard()
                }
            }
            if (ticket != null && (state in TERMINAL || state.startsWith("person/"))) {
                val at = endedAt ?: System.nanoTime().also { endedAt = it }
                if (System.nanoTime() - at > TimeUnit.SECONDS.toNanos(30)) return hasCard()
            } else endedAt = null
            Thread.sleep(2000)
        }
        return hasCard()
    }

    fun elapsedMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
    var startedNs = System.nanoTime()

    private fun sighting(): TicketSighting? {
        val projects = try { chain.projects() } catch (_: Exception) { return null }
        for (project in projects) {
            val view = try { chain.read(project) } catch (_: Exception) { null } ?: continue
            val tickets = view.optJSONArray("tickets") ?: continue
            if (tickets.length() == 0) continue
            val ticket = tickets.getJSONObject(0)
            val worker = ticket.optJSONObject("worker") ?: JSONObject()
            return TicketSighting(
                project = project,
                state = ticket.optString("state"),
                preview = ticket.optString("preview"),
                turnStatus = worker.optJSONObject("turnStatus")?.optString("state").orEmpty(),
                lastError = worker.optJSONObject("lastError")?.toString().orEmpty(),
                ticketsTotal = view.optInt("tickets_total", 0),
                endedReason = ticket.optJSONObject("ended")?.optString("reason").orEmpty(),
                ticketId = ticket.optString("ticket_id"),
            )
        }
        return TicketSighting("", "no-ticket", "", "", "", 0, "")
    }

    /**
     * The latest report of a ticket the compact card only showed as stopped. The detail read holds
     * the report's full sentence, so the confirmation wording is not cut at 160 characters.
     */
    private fun latestStopReport(sighting: TicketSighting): StopReport? {
        if (sighting.ticketId.isBlank()) return null
        val state = sighting.state.substringAfterLast('/')
        if (state != "blocked" && state != "failed" && !sighting.state.startsWith("person/")) return null
        val detail = runCatching { chain.read(sighting.project, "ticket/${sighting.ticketId}") }.getOrNull()
        detail?.let(StopReports::from)?.let { return it }
        // The ticket resource view carries the latest report's full sentence in `text`.
        val summary = detail?.optString("text")?.takeIf(String::isNotBlank) ?: sighting.preview
        return StopReports.fromCompact(sighting.ticketId, sighting.state, summary)
    }

    /** The ticket is stopped, so the user's answer is the only thing that can move it. */
    private fun waitingOnUser(sighting: TicketSighting, report: StopReport?): Boolean =
        sighting.state.startsWith("person/") ||
            sighting.state.substringAfterLast('/') in setOf("blocked", "failed") ||
            report?.let(StopReports::waitsForUser) == true

    companion object {
        /** A user who is asked more often than this has not been served; the run ends undelivered. */
        const val MAX_QUESTIONS = 3
        val TERMINAL = setOf("completed", "dropped", "failed", "person/failed", "stopped")
    }
}

internal object DiagnosticDigestReader {
    private val INTERESTING = setOf(
        "model.request", "model.response", "workspace.tool.started", "workspace.tool.completed",
        "workspace.tool.failed", "workspace.invalid_model_output", "workspace.model.completed_without_output",
        "ticket.ended", "trigger.received", "delivery.owed", "delivery.retry", "delivery.retry_failed",
        "delivery.replied", "delivery.failed",
    )

    fun read(log: DiagnosticLog): DiagnosticDigest {
        val events = log.traceIds().flatMap { trace ->
            runCatching { val rows = log.readTrace(trace); (0 until rows.length()).map(rows::getJSONObject) }.getOrElse { emptyList() }
        }
        fun session(event: JSONObject) = event.optJSONObject("businessRefs")?.optString("sessionId").orEmpty()
        val calls = events.filter { it.optString("eventType") == "model.request" }
        fun count(prefix: String, exact: Boolean = false) = calls.count {
            val id = session(it)
            if (exact) id.isEmpty() else id.startsWith(prefix)
        }
        val tools = mutableMapOf<String, Int>()
        for (event in events) {
            val type = event.optString("eventType")
            if (!type.startsWith("workspace.tool.")) continue
            tools[type] = (tools[type] ?: 0) + 1
        }
        val interesting = events.filter { it.optString("eventType") in INTERESTING }.map { event ->
            JSONObject().put("eventType", event.optString("eventType")).put("at", event.optLong("at"))
                .put("session", session(event)).put("elapsedMs", elapsedOf(event)).apply {
                    val type = event.optString("eventType")
                    if (type.startsWith("workspace.tool.")) {
                        val data = eventData(log, event)
                        val call = data?.optJSONObject("call")
                        call?.optJSONObject("function")?.optString("name")?.takeIf(String::isNotBlank)?.let { put("tool", it) }
                        call?.optJSONObject("function")?.optString("arguments")?.takeIf(String::isNotBlank)?.let { put("arguments", it.take(300)) }
                        data?.opt("succeeded")?.let { put("succeeded", it) }
                        data?.optString("result")?.takeIf(String::isNotBlank)?.let { put("result", it.take(300)) }
                    } else if (type == INVALID_OUTPUT || type == EMPTY_COMPLETION) {
                        val data = eventData(log, event)
                        data?.optString("kind")?.takeIf(String::isNotBlank)?.let { put("kind", it) }
                        data?.optString("message")?.takeIf(String::isNotBlank)?.let { put("message", it.take(300)) }
                    }
                }
        }
        var invalidReason = ""
        var invalidReasonOffset = Long.MIN_VALUE
        for (event in events) {
            val type = event.optString("eventType")
            if (type != INVALID_OUTPUT && type != EMPTY_COMPLETION) continue
            val data = eventData(log, event)
            val kind = data?.optString("kind").orEmpty()
            val message = data?.optString("message").orEmpty()
            val reason = when {
                kind.isNotBlank() && message.isNotBlank() -> "$kind: ${message.take(300)}"
                kind.isNotBlank() -> kind
                message.isNotBlank() -> message.take(300)
                type == EMPTY_COMPLETION -> "completed_without_output"
                else -> continue
            }
            val offset = event.optLong("monotonicOffsetNs")
            if (offset >= invalidReasonOffset) {
                invalidReason = reason
                invalidReasonOffset = offset
            }
        }
        return DiagnosticDigest(
            assistantCalls = count("", exact = true),
            orchestratorCalls = count("orchestrator"),
            workerCalls = count("worker"),
            subagentCalls = count("subagent"),
            invalidModelOutputs = events.count { it.optString("eventType") == INVALID_OUTPUT },
            emptyCompletions = events.count { it.optString("eventType") == EMPTY_COMPLETION },
            lastInvalidReason = invalidReason,
            toolCalls = tools,
            interesting = interesting,
        )
    }

    internal fun eventData(log: DiagnosticLog, event: JSONObject): JSONObject? {
        val reference = event.optJSONObject("dataRef") ?: return null
        return runCatching { JSONObject(log.readEvidence(reference).toString(Charsets.UTF_8)) }.getOrNull()
    }

    private fun elapsedOf(event: JSONObject): Long =
        event.optLong("monotonicOffsetNs").takeIf { it > 0 }?.let { TimeUnit.NANOSECONDS.toMillis(it) } ?: 0L

    private const val INVALID_OUTPUT = "workspace.invalid_model_output"
    private const val EMPTY_COMPLETION = "workspace.model.completed_without_output"
}

internal object QualityReview {
    /** A mechanical signal only: whether the report/card body is about the request. Human judgement still decides. */
    fun note(case: BenchmarkCase, bodies: List<String>): String {
        if (bodies.isEmpty()) return "未交付，无正文可评。"
        val text = bodies.joinToString("\n")
        val keywords = Regex("[A-Za-z]{3,}|[\\u4e00-\\u9fa5]{2,6}").findAll(case.request.orEmpty())
            .map { it.value.lowercase() }.filter { it.length >= 3 }.distinct().take(8).toList()
        val hits = keywords.filter { text.lowercase().contains(it) }
        val head = "自动检查（仅作提示，需人工确认）：正文 ${bodies.size} 份、共 ${text.length} 字符（含对话交付、卡片与 workspace 报告）；" +
            "请求关键词命中 ${hits.size}/${keywords.size}" + (if (keywords.isEmpty()) "" else "（${hits.joinToString("、")}）") + "。"
        return head
    }
}

internal fun sourceFiles(root: File): List<File> = root.listFiles().orEmpty().filter { it.isFile }
