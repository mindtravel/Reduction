package com.mindtravel.reduction.checks.deliverybenchmarks

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fake beta worker's report is judged by the same rule the live benchmark uses. */
class DeliveryVerdictTest {
    private val pointer = listOf("整理完成，结果在 学习/考研英语作文整理.md")

    @Test
    fun aWorkspaceFileWithoutACardDoesNotDeliver() {
        val outcome = deliveryOutcome(completed = true, delivered = true, cards = 0, workspaceReports = 1,
            declared = 0, deliveries = pointer, missing = emptyList(), cardRequired = true)

        assertFalse(outcome.pointerWithoutBody)
        assertFalse(outcome.deliveredForVerdict)
    }

    @Test
    fun aCardDeliversEvenWhenTheSentencePointsAtIt() {
        val outcome = deliveryOutcome(completed = true, delivered = true, cards = 1, workspaceReports = 0,
            declared = 0, deliveries = pointer, missing = emptyList(), cardRequired = true)

        assertTrue(outcome.deliveredForVerdict)
    }

    @Test
    fun aBarePointerWithNothingBehindItStillFails() {
        val outcome = deliveryOutcome(completed = true, delivered = true, cards = 0, workspaceReports = 0,
            declared = 0, deliveries = pointer, missing = emptyList(), cardRequired = true)

        assertTrue(outcome.pointerWithoutBody)
        assertFalse(outcome.deliveredForVerdict)
    }
}
