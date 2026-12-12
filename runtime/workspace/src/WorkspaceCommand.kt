package com.mindtravel.reduction.runtime.workspace

import java.io.File
import java.util.concurrent.CancellationException

data class WorkspaceCommandMount(val directory: File, val writable: Boolean)

/** Approved mounts and environment, with a live authorization check supplied by the caller. */
data class WorkspaceCommandAccess(
    val mounts: List<WorkspaceCommandMount>,
    val excluded: List<File>,
    val environment: Map<String, String> = emptyMap(),
    val checkCurrent: () -> Unit,
)

data class WorkspaceCommandResult(
    val kind: String,
    val directory: String,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
    val cancelled: Boolean,
    val processTreeExited: Boolean,
    val supervisorPid: Long,
    val observedPids: List<Long>,
)

class WorkspaceCommandFailed(val result: WorkspaceCommandResult, message: String) : IllegalStateException(message)
class WorkspaceCommandCancelled(val result: WorkspaceCommandResult) :
    CancellationException("Workspace command cancelled after its process tree exited")

/** A native supervisor owns the process tree and its control pipes. */
fun interface WorkspaceCommandSupervisor {
    fun start(): Process
}
