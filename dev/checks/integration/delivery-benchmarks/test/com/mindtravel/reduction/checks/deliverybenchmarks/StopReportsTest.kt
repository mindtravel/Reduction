package com.mindtravel.reduction.checks.deliverybenchmarks

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StopReportsTest {
    @Test
    fun readsTheLatestReportFromATicketDetail() {
        val detail = JSONObject(
            """
            {"id":"ticket-1","state":"open","assignments":[
              {"id":"a1","report":{"state":"ready","summary":"旧结果","at":"2026-01-01T00:00:00Z"}},
              {"id":"a2","report":{"state":"blocked","summary":"先请你核对这份清单，确认无误后我再做总结和建议","at":"2026-01-01T00:10:00Z"}}
            ]}
            """.trimIndent(),
        )
        val report = StopReports.from(detail)
        assertNotNull(report)
        assertEquals("ticket-1", report!!.ticketId)
        assertEquals("blocked", report.state)
        assertEquals("2026-01-01T00:10:00Z", report.at)
        assertTrue(StopReports.waitsForUser(report))
    }

    @Test
    fun aBlockedReportStopsAndAFailedOneOnlyWithConfirmationWords() {
        assertTrue(StopReports.waitsForUser(StopReport("t", "blocked", "", "")))
        assertTrue(StopReports.waitsForUser(StopReport("t", "person/blocked", "还在等", "")))
        assertTrue(StopReports.waitsForUser(StopReport("t", "failed", "请确认后我再继续", "")))
        assertTrue(StopReports.waitsForUser(StopReport("t", "person/failed", "先请你核对这份清单，确认无误后我再做总结和建议", "")))
        assertFalse(StopReports.waitsForUser(StopReport("t", "failed", "命令执行失败，无法继续", "")))
        assertFalse(StopReports.waitsForUser(StopReport("t", "ready", "请确认后领取", "")))
    }

    @Test
    fun aCompactStoppedTicketHasNoReportTimeAndStillReadsTheSameWay() {
        val compact = StopReports.from(JSONObject("""{"ticket_id":"t2","state":"person/blocked","preview":"先请核对"}"""))
        assertNull(compact)
        assertEquals("t2", StopReports.fromCompact("t2", "person/failed", "请确认").ticketId)
        assertTrue(StopReports.waitsForUser(StopReports.fromCompact("t2", "person/failed", "请确认")))
    }

    @Test
    fun sendsContinueOncePerReportAndRecordsTheTraceRow() {
        val sent = mutableListOf<String>()
        val trace = mutableListOf<JSONObject>()
        val prompter = StopPrompter(
            reply = "继续",
            maxPerTicket = DeliveryRun.MAX_QUESTIONS,
            send = { sent.add(it); true },
            onPush = { report, push -> trace.add(StopReports.trace(report, "继续", push, 42L)) },
            onExhausted = {},
        )
        val report = StopReport("ticket-1", "blocked", "先请你核对这份清单，确认无误后我再做总结和建议", "at-1")
        prompter.consider(report)
        prompter.consider(report)

        assertEquals(listOf("继续"), sent)
        assertEquals(1, prompter.totalPushes)
        val row = trace.single()
        assertEquals("user", row.getString("source"))
        assertEquals("继续", row.getString("answered"))
        assertEquals("ticket", row.getString("where"))
        assertEquals(1, row.getInt("push"))
        assertEquals(report.summary, row.getString("asked"))
    }

    @Test
    fun anotherStopAfterTheLimitEndsTheRunInsteadOfPromptingForever() {
        val sent = mutableListOf<String>()
        var exhausted: Int? = null
        val prompter = StopPrompter(
            reply = "继续",
            maxPerTicket = DeliveryRun.MAX_QUESTIONS,
            send = { sent.add(it); true },
            onPush = { _, _ -> },
            onExhausted = { exhausted = it },
        )
        repeat(DeliveryRun.MAX_QUESTIONS) { index ->
            prompter.consider(StopReport("ticket-1", "blocked", "请确认第 ${index + 1} 版", "at-${index + 1}"))
        }
        assertEquals(DeliveryRun.MAX_QUESTIONS, sent.size)
        assertNull(exhausted)

        // A new stop after every allowed push must not send a fourth answer.
        prompter.consider(StopReport("ticket-1", "blocked", "请确认第 4 版", "at-4"))
        assertEquals(DeliveryRun.MAX_QUESTIONS, sent.size)
        assertEquals(DeliveryRun.MAX_QUESTIONS, exhausted)
        assertEquals(DeliveryRun.MAX_QUESTIONS, prompter.exhaustedAfter)
    }

    @Test
    fun anIdenticalStopAfterResumingCountsAsANewPush() {
        val sent = mutableListOf<String>()
        val prompter = StopPrompter(
            reply = "继续",
            maxPerTicket = DeliveryRun.MAX_QUESTIONS,
            send = { sent.add(it); true },
            onPush = { _, _ -> },
            onExhausted = {},
        )
        val report = StopReport("ticket-1", "blocked", "请确认", "")
        prompter.observe("ticket-1", "person/blocked")
        prompter.consider(report)
        prompter.observe("ticket-1", "person/blocked")
        prompter.consider(report)
        assertEquals(1, sent.size)

        prompter.observe("ticket-1", "working")
        prompter.observe("ticket-1", "person/blocked")
        prompter.consider(report)
        assertEquals(2, sent.size)
        assertEquals(2, prompter.totalPushes)
    }

    @Test
    fun aRefusedSendIsNotRetriedForTheSameReport() {
        var attempts = 0
        val prompter = StopPrompter(
            reply = "继续",
            maxPerTicket = DeliveryRun.MAX_QUESTIONS,
            send = { attempts += 1; false },
            onPush = { _, _ -> },
            onExhausted = {},
        )
        val report = StopReport("ticket-1", "blocked", "请确认", "at-1")
        prompter.consider(report)
        prompter.consider(report)
        assertEquals(1, attempts)
        assertEquals(0, prompter.totalPushes)
    }
}
