package com.mindtravel.reduction.desktop.workorder

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** WO01–WO10: the user-facing object is a work order, not a queued ticket. */
class WorkOrderLifecycleContractTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var driver: WorkOrderLifecycleDriver

    @Before fun open() {
        driver = ProductionWorkOrderLifecycleDriver.open(
            temporary.newFolder("workorder-sut"),
            mapOf("HIAS_stuff" to "清理积压任务、确认待答、保留真实未交付工作")
        )
    }

    @After fun close() { if (::driver.isInitialized) driver.close() }

    @Test fun wo01IntentCreatesOneWorkOrderWithoutVisibleQueuedRequest() {
        val result = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        assertTrue(result.reason, result.accepted)
        assertNotNull(result.workOrderId)
        assertNotNull(result.executionId)
        val orders = driver.list("HIAS_stuff")
        assertEquals(1, orders.size)
        assertEquals("清理积压任务", orders.single().title)
        assertNotEquals(WorkOrderState.NEEDS_USER, orders.single().state)
        assertEquals(1, orders.single().executionIds.size)
    }

    @Test fun wo02FeedbackUpdatesSameWorkOrderAndSupersedesPriorExecution() {
        val first = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        val second = driver.feedback("HIAS_stuff", first.workOrderId!!, "只清理 HIAS_stuff，不要动别的工作区", "origin-2")
        assertTrue(second.reason, second.accepted)
        assertEquals(first.workOrderId, second.workOrderId)
        val order = driver.list("HIAS_stuff").single()
        assertEquals("清理积压任务", order.title)
        assertEquals(2, order.executionIds.size)
        val old = driver.executions("HIAS_stuff", order.id).single { it.id == first.executionId }
        assertTrue(old.state == ExecutionState.SUPERSEDED || old.state == ExecutionState.STOPPED)
        assertEquals(second.executionId, old.supersededBy)
        assertNotNull(old.receipt)
    }

    @Test fun wo03DistinctIntentCreatesASecondWorkOrder() {
        val first = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        val second = driver.intake("HIAS_stuff", "整理论文卡片", "origin-2")
        assertTrue(first.accepted && second.accepted)
        assertNotEquals(first.workOrderId, second.workOrderId)
        assertEquals(2, driver.list("HIAS_stuff").size)
    }

    @Test fun wo04AmbiguousMessageAsksTheUserAndCreatesNothing() {
        val result = driver.intake("HIAS_stuff", "再改一下", "origin-1", workspaceSummary = null)
        assertFalse(result.accepted)
        assertNotNull(result.question)
        assertNull(result.workOrderId)
        assertTrue(driver.list("HIAS_stuff").isEmpty())
    }

    @Test fun wo05ReplayedOriginIsIdempotent() {
        val first = driver.intake("HIAS_stuff", "清理积压任务", "same-origin")
        val replay = driver.intake("HIAS_stuff", "清理积压任务", "same-origin")
        assertTrue(replay.accepted)
        assertTrue(replay.replayed)
        assertEquals(first.workOrderId, replay.workOrderId)
        assertEquals(first.executionId, replay.executionId)
        assertEquals(1, driver.list("HIAS_stuff").size)
        assertEquals(1, driver.executions("HIAS_stuff", first.workOrderId!!).size)
    }

    @Test fun wo06TaskListContainsWorkOrdersAndNestedExecutionsOnly() {
        val first = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        driver.feedback("HIAS_stuff", first.workOrderId!!, "保留真实未交付工作", "origin-2")
        val order = driver.list("HIAS_stuff").single()
        assertEquals(2, order.executionIds.size)
        assertEquals(setOf(first.executionId, driver.executions("HIAS_stuff", order.id).last().id), order.executionIds.toSet())
    }

    @Test fun wo07UserCannotRenameChiefTitle() {
        val result = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        val rename = driver.rename("HIAS_stuff", result.workOrderId!!, "用户自己起的标题")
        assertFalse(rename.accepted)
        assertNotNull(rename.reason)
        assertEquals("清理积压任务", driver.list("HIAS_stuff").single().title)
    }

    @Test fun wo08WorkspaceSummarySelectsTheWorkspaceAndFallbackAsks() {
        assertTrue(driver.intake("HIAS_stuff", "清理积压任务", "origin-1").accepted)
        val unresolved = driver.intake("unknown-project", "清理积压任务", "origin-2", workspaceSummary = null)
        assertFalse(unresolved.accepted)
        assertNotNull(unresolved.question)
    }

    @Test fun wo09ManagementRequiresAWorkOrderReference() {
        val result = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        assertTrue(result.accepted)
        val byTitle = driver.manageWithTitle("HIAS_stuff", "清理积压任务")
        assertFalse(byTitle.accepted)
        assertNotNull(byTitle.reason)
    }

    @Test fun wo10LegacyCleanupPreservesReceiptsAndLeavesOnlyValidWorkOrders() {
        val result = driver.intake("HIAS_stuff", "清理积压任务", "origin-1")
        assertTrue(result.accepted)
        val cleanup = driver.cleanupLegacy("HIAS_stuff")
        assertTrue(cleanup.reason, cleanup.preservedReceipts > 0)
        assertEquals(1, driver.list("HIAS_stuff").size)
    }
}
