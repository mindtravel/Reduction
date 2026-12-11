package com.mindtravel.reduction.checks.deliverybenchmarks

import org.json.JSONObject

/**
 * A ticket's latest worker report read from the same ticket view a person uses. The benchmark only
 * needs what the report says about stopping: its state and the sentence it left the person with.
 */
internal data class StopReport(val ticketId: String, val state: String, val summary: String, val at: String) {
    /** The report's own identity: its words and, when the read has one, the report time. */
    val key: String get() = "$ticketId|$at|$state|$summary"
}

internal object StopReports {
    private val CONFIRMATION = listOf(
        "确认无误", "请确认", "请你确认", "请您确认", "等你确认", "等您确认",
        "待你确认", "待您确认", "确认后", "确认之后", "请核对", "请你核对", "请您核对",
        "核对一下", "核对后", "please confirm", "let me know",
    )

    /**
     * The latest report on a ticket, read from a ticket detail's assignments. A compact card has no
     * assignments, so it is read through [fromCompact] instead.
     */
    fun from(read: JSONObject): StopReport? {
        val ticketId = read.optString("ticket_id").ifBlank { read.optString("id") }
        val assignments = read.optJSONArray("assignments") ?: return null
        for (index in assignments.length() - 1 downTo 0) {
            val report = assignments.optJSONObject(index)?.optJSONObject("report") ?: continue
            return StopReport(ticketId, report.optString("state"), report.optString("summary"), report.optString("at"))
        }
        return null
    }

    fun fromCompact(ticketId: String, state: String, summary: String): StopReport =
        StopReport(ticketId, state, summary, "")

    /**
     * A blocked report always stops for the person. A failed one only does when its own words ask
     * the person to confirm; a failed report that describes a real failure is left to fail.
     */
    fun waitsForUser(report: StopReport): Boolean = when (report.state.substringAfterLast('/')) {
        "blocked" -> true
        "failed" -> awaitingConfirmation(report.summary)
        else -> false
    }

    fun awaitingConfirmation(summary: String): Boolean =
        summary.isNotBlank() && CONFIRMATION.any { summary.contains(it, ignoreCase = true) }

    /** The trace row the answer leaves behind, so the verdict and evidence show the push. */
    fun trace(report: StopReport, reply: String, push: Int, elapsedMs: Long): JSONObject =
        JSONObject().put("source", "user").put("elapsedMs", elapsedMs)
            .put("asked", report.summary.take(400)).put("answered", reply)
            .put("where", "ticket").put("push", push)
}

/**
 * Turns a stop report into the user's minimal "继续": one answer per report, at most
 * [maxPerTicket] answers for the same ticket. The next stop after that ends the run instead of
 * prompting forever.
 */
internal class StopPrompter(
    private val reply: String,
    private val maxPerTicket: Int,
    private val send: (String) -> Boolean,
    private val onPush: (StopReport, Int) -> Unit,
    private val onExhausted: (Int) -> Unit,
) {
    private val handled = mutableSetOf<String>()
    private val pushesByTicket = mutableMapOf<String, Int>()
    private val stopEpisodes = mutableMapOf<String, Int>()
    private val stopping = mutableSetOf<String>()

    /** How many answers were actually sent; the evidence count. */
    var totalPushes = 0
        private set

    /** The per-ticket count that was already at the limit when another stop arrived. */
    var exhaustedAfter: Int? = null
        private set

    /**
     * Counts a new stop episode each time a ticket leaves a stopped state and stops again. The
     * ticket read has no report time, so this keeps an identical repeated sentence from looking
     * like the report already answered.
     */
    fun observe(ticketId: String, state: String) {
        if (ticketId.isBlank()) return
        if (state.substringAfterLast('/') in setOf("blocked", "failed")) {
            if (stopping.add(ticketId)) stopEpisodes[ticketId] = (stopEpisodes[ticketId] ?: 0) + 1
        } else stopping.remove(ticketId)
    }

    fun consider(report: StopReport?) {
        if (reply.isBlank() || report == null || !StopReports.waitsForUser(report)) return
        val key = "${report.ticketId}|${stopEpisodes[report.ticketId] ?: 0}|${report.key}"
        // Mark before sending so a refused send can never make the loop try the same report again.
        if (!handled.add(key)) return
        val answered = pushesByTicket[report.ticketId] ?: 0
        if (answered >= maxPerTicket) {
            exhaustedAfter = answered
            onExhausted(answered)
            return
        }
        if (!send(reply)) return
        pushesByTicket[report.ticketId] = answered + 1
        totalPushes += 1
        onPush(report, answered + 1)
    }
}
