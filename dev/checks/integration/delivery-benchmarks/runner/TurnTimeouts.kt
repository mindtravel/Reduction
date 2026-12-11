package com.mindtravel.reduction.checks.deliverybenchmarks

import java.util.concurrent.TimeUnit

/**
 * One live turn gets its own bound so a stuck state machine fails the case with the state it saw,
 * instead of waiting out the whole run budget. Both bounds are wall-clock deadlines in nanos.
 */
internal object TurnTimeouts {
    fun deadline(nowNanos: Long, budgetNanos: Long, overallNanos: Long): Long =
        minOf(overallNanos, nowNanos + budgetNanos)

    /** The reason printed to the case and written into the trace when a turn produces nothing. */
    fun describe(turn: Int, phase: String, seconds: Long, states: String, lastEvent: String): String =
        "第${turn}轮${phase}在 ${seconds}s 内没有得到结果" +
            "（工单：${states.ifBlank { "无" }}；最后事件：${lastEvent.ifBlank { "无" }}）"

    /**
     * The first failure of a stopped ticket that produced nothing more. It names the state the
     * ticket was left in and the worker's own last sentence, so the next run starts from facts.
     */
    fun describeStop(reply: String, state: String, report: StopReport?, pushes: Int, seconds: Long): String {
        val waited = if (pushes > 0) "第 ${pushes} 次推动「$reply」后，执行者 ${seconds}s 内没有新动作"
        else "执行者 ${seconds}s 内没有新动作"
        val said = report?.summary?.takeIf(String::isNotBlank)?.take(300) ?: "无"
        return "未交付：工单停在 ${state.ifBlank { "unknown" }}，$waited；最后一条执行者报告：$said"
    }
}

/**
 * Bounds a ticket that is waiting for the user. A ticket told "继续" that then reports nothing is
 * the path that used to sit until the whole run budget: it now waits only one turn budget for a
 * new report, state change or delivery before the case ends undelivered.
 */
internal class StopStall(
    private val budgetNanos: Long,
    private val now: () -> Long = System::nanoTime,
) {
    private var markedNs: Long? = null
    private var pushes = 0

    /** The ticket is waiting on the user; arm the clock only if it is not already armed. */
    fun waiting() {
        if (markedNs == null) markedNs = now()
    }

    /** A new report, a state change, a delivery or a push restarts the wait. */
    fun progress() {
        if (markedNs != null) markedNs = now()
    }

    fun pushed(number: Int) {
        pushes = number
        progress()
    }

    fun expired(): Boolean = markedNs?.let { now() - it > budgetNanos } ?: false

    fun clear() {
        markedNs = null
    }

    fun record(state: String, report: StopReport?): StopStallRecord =
        StopStallRecord(state, report, pushes, TimeUnit.NANOSECONDS.toSeconds(budgetNanos))
}

/** What the wait looked like when it was ended by the turn budget. */
internal data class StopStallRecord(
    val state: String,
    val report: StopReport?,
    val pushes: Int,
    val seconds: Long,
)
