package com.mindtravel.reduction.checks.deliverybenchmarks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * A fake worker stands in for the real one: it reports blocked once, the benchmark answers
 * "继续", and then it produces nothing. The clock is virtual, so the case ends in the turn
 * budget without the test waiting for real minutes.
 */
class StopStallTest {
    @Test
    fun aBlockedWorkerToldToContinueAndThenQuietEndsUndeliveredWithinTheTurnBudget() {
        val budget = TimeUnit.SECONDS.toNanos(30)
        var clock = 0L
        val stall = StopStall(budget) { clock }
        val sent = mutableListOf<String>()
        val prompter = StopPrompter(
            reply = "继续",
            maxPerTicket = DeliveryRun.MAX_QUESTIONS,
            send = { sent.add(it); true },
            onPush = { _, number -> stall.pushed(number) },
            onExhausted = {},
        )
        val report = StopReport("ticket-1", "blocked", "环境里找不到资料，无法开始汇总", "")

        // The worker reports blocked; the ticket waits for the user and the benchmark answers once.
        stall.waiting()
        prompter.consider(report)

        var delivered = false
        var outcome: StopStallRecord? = null
        val runDeadline = TimeUnit.MINUTES.toNanos(30)
        while (clock < runDeadline) {
            // Nothing new arrives: no report, no state change, no delivery.
            if (stall.expired()) {
                outcome = stall.record("person/answer", report)
                delivered = false
                break
            }
            clock += TimeUnit.SECONDS.toNanos(1)
        }

        assertEquals(listOf("继续"), sent)
        assertFalse(delivered)
        assertNotNull("the wait must end, not run out the whole budget", outcome)
        assertEquals(1, outcome!!.pushes)
        assertEquals("person/answer", outcome!!.state)
        assertEquals(30L, outcome!!.seconds)

        val reason = TurnTimeouts.describeStop("继续", outcome!!.state, outcome!!.report, outcome!!.pushes, outcome!!.seconds)
        assertTrue(reason, reason.contains("person/answer"))
        assertTrue(reason, reason.contains("找不到资料"))
        assertTrue(reason, reason.contains("第 1 次推动"))
    }

    @Test
    fun aTicketWaitingOnTheUserWithNoQuestionAlsoEndsAfterTheBudget() {
        val budget = TimeUnit.SECONDS.toNanos(30)
        var clock = 0L
        val stall = StopStall(budget) { clock }

        stall.waiting()
        assertFalse("the first moment must not count as expired", stall.expired())
        clock += budget + 1
        assertTrue(stall.expired())

        val outcome = stall.record("person/answer", null)
        assertEquals(0, outcome.pushes)
        val reason = TurnTimeouts.describeStop("继续", outcome.state, outcome.report, outcome.pushes, outcome.seconds)
        assertTrue(reason, reason.contains("没有新动作"))
        assertTrue(reason, reason.contains("最后一条执行者报告：无"))
    }

    @Test
    fun aNewReportOrDeliveryRestartsTheBudget() {
        val budget = TimeUnit.SECONDS.toNanos(30)
        var clock = 0L
        val stall = StopStall(budget) { clock }

        stall.waiting()
        clock += TimeUnit.SECONDS.toNanos(20)
        stall.progress()
        clock += TimeUnit.SECONDS.toNanos(20)
        assertFalse("a report within the budget keeps the wait alive", stall.expired())
        clock += TimeUnit.SECONDS.toNanos(11)
        assertTrue(stall.expired())
    }
}
