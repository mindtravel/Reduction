package com.mindtravel.reduction.desktop.workorder

import java.io.File

/** Test-only SPI. Production mapping must live behind this seam; no fixture policy here. */
interface WorkOrderLifecycleDriver : AutoCloseable {
    fun intake(project: String, message: String, origin: String, workspaceSummary: String? = null): IntakeOutcome
    fun feedback(project: String, workOrderId: String, message: String, origin: String): IntakeOutcome
    fun rename(project: String, workOrderId: String, title: String): RenameOutcome
    fun list(project: String): List<WorkOrderView>
    fun executions(project: String, workOrderId: String): List<ExecutionView>
    fun manageWithTitle(project: String, title: String): ManagementOutcome
    fun cleanupLegacy(project: String): CleanupOutcome

    interface Factory {
        fun open(root: File, summaries: Map<String, String> = emptyMap()): WorkOrderLifecycleDriver
    }
}

enum class WorkOrderState { PLANNING, RUNNING, NEEDS_USER, REVIEW, DONE, CANCELLED }
enum class ExecutionState { PLANNING, RUNNING, STOPPED, SUPERSEDED, FAILED, RETURNED, ACCEPTED }

data class IntakeOutcome(
    val accepted: Boolean,
    val workOrderId: String? = null,
    val executionId: String? = null,
    val question: String? = null,
    val replayed: Boolean = false,
    val reason: String? = null
)

data class RenameOutcome(val accepted: Boolean, val reason: String? = null)
data class ManagementOutcome(val accepted: Boolean, val reason: String? = null)
data class CleanupOutcome(val migrated: Int = 0, val archived: Int = 0, val preservedReceipts: Int = 0, val reason: String? = null)

data class WorkOrderView(
    val id: String,
    val project: String,
    val title: String,
    val state: WorkOrderState,
    val executionIds: List<String>,
    val pendingQuestions: Int = 0
)

data class ExecutionView(
    val id: String,
    val state: ExecutionState,
    val requirements: String,
    val supersededBy: String? = null,
    val receipt: String? = null
)

object ProductionWorkOrderLifecycleDriver {
    fun open(root: File, summaries: Map<String, String> = emptyMap()): WorkOrderLifecycleDriver {
        throw AssertionError(
            "UNIMPLEMENTED_DRIVER: install a WorkOrderLifecycleDriver.Factory mapping the real " +
                "WorkOrders/Chief intake, execution history, task list and migration"
        )
    }
}
