package com.mindtravel.reduction.harness

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DispatchTest {
    @Test fun originalAndAttemptFollowDifferentTransitions() {
        val running = WorkflowEvent.Dispatch.apply(WorkflowState.Ready)
        val unknown = DispatchEvent.Unconfirmed.apply(DispatchEvent.Send.apply(DispatchPhase.Reserved))
        assertEquals(DispatchPhase.Sending, unknown)
        assertFailsWith<IllegalArgumentException> { DispatchEvent.Send.apply(unknown) }
        assertFailsWith<IllegalArgumentException> { WorkflowEvent.Approve.apply(running) }
        assertEquals(WorkflowState.Accepted, WorkflowEvent.Approve.apply(WorkflowEvent.Delivered.apply(running)))
    }

    @Test fun readOnlyResultDestinationBlocks701BeforeStaffLaunch() {
        val spec = ProduceArtifacts(listOf("result/navigation.png", "result/edit-reopen.png"))
        val failed = spec.checkOutputs { it != "result/edit-reopen.png" }
        assertEquals(DispatchBlock(BlockReason.OUTPUT_NOT_WRITABLE, Route.Launcher, "result/edit-reopen.png"), failed)
        assertNull(spec.checkOutputs { true })
        listOf("result/", "result/../old.png", "C:/previous.png", "result/NUL.").forEach { path ->
            assertEquals(BlockReason.INVALID_OUTPUT, ProduceArtifacts(listOf(path)).checkOutputs { error("must not probe") }?.reason)
        }
    }

    @Test fun incomplete629HandoffReturnsToUpstream() {
        val missing = ReviewDelivery(ReviewTarget("", "", 0, emptyList())).blockingIssue()
        assertEquals(BlockReason.REVIEW_HANDOFF_INCOMPLETE, missing?.reason)
        assertEquals(Route.Upstream, missing?.route)
        assertNull(ReviewDelivery(ReviewTarget("619", "698", 2, listOf("verify parent 616"))).blockingIssue())
    }

}
