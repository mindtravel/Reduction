package com.mindtravel.reduction.plugin.skill.harness

import com.mindtravel.reduction.runtime.api.tasks.BlockReason
import com.mindtravel.reduction.runtime.api.tasks.DispatchBlock
import com.mindtravel.reduction.runtime.api.tasks.ProduceArtifacts
import com.mindtravel.reduction.runtime.api.tasks.ReviewDelivery
import com.mindtravel.reduction.runtime.api.tasks.ReviewTarget
import com.mindtravel.reduction.runtime.api.tasks.Route
import com.mindtravel.reduction.runtime.api.tasks.blockingIssue
import com.mindtravel.reduction.runtime.api.tasks.checkOutputs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DispatchTest {
    @Test fun readOnlyResultDestinationBlocks701BeforeWorkerLaunch() {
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
