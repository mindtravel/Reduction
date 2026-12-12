package com.mindtravel.reduction.runtime.workspace

import java.io.File
import java.util.concurrent.CancellationException

data class WorkspaceCommandMount(val directory: File, val writable: Boolean)

/** Approved mounts and environment, with a live authorization check supplied by the caller. */
data class WorkspaceCommandAccess(
    val mounts: List<WorkspaceCommandMount>,
    val excluded: List<File>,
    val environment: Map<String, String> = emptyMap(),
    /**
     * An application-owned directory for the native supervisor's private staging tree. It must be
     * outside every mount or listed in [excluded] when a broad mount contains it.
     */
    val stagingRoot: File? = null,
    /** The application-owned directory holding the grant manifests reconciled on settings changes. */
    val stateRoot: File? = null,
    /** The folder whose path names the stable sandbox identity (the ticket's primary workspace). */
    val identityRoot: File? = null,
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
    val timedOut: Boolean = false,
)

class WorkspaceCommandFailed(val result: WorkspaceCommandResult, message: String) : IllegalStateException(message)

/** The helper refused before it ran the command (folder missing, identity/authorization failed). */
class WorkspaceCommandRefused(val code: String, val path: String?, message: String) : IllegalStateException(message)
class WorkspaceCommandCancelled(val result: WorkspaceCommandResult) :
    CancellationException("Workspace command cancelled after its process tree exited")

/** A native supervisor owns the process tree and its control pipes. */
fun interface WorkspaceCommandSupervisor {
    fun start(): Process
}
