package com.mindtravel.reduction.checks.deliverybenchmarks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnTimeoutsTest {
    @Test fun aTurnNeverWaitsPastTheRunDeadline() {
        assertEquals(1_000L, TurnTimeouts.deadline(500L, 1_000L, 1_000L))
        assertEquals(600L, TurnTimeouts.deadline(500L, 100L, 10_000L))
    }

    @Test fun theReasonNamesTheTurnStateAndLastEvent() {
        val reason = TurnTimeouts.describe(7, "回复", 300L, "working、completed", "model.response@123ms")
        assertTrue(reason, reason.contains("第7轮"))
        assertTrue(reason, reason.contains("300s"))
        assertTrue(reason, reason.contains("working、completed"))
        assertTrue(reason, reason.contains("model.response@123ms"))
    }
}
