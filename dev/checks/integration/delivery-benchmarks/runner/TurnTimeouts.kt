package com.mindtravel.reduction.checks.deliverybenchmarks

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
}
