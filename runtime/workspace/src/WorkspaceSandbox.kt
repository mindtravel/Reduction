package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import org.json.JSONObject
import java.io.File

/** One authorized folder, its stored permission tier and whether .git deletion is protected. */
data class AuthorizedRoot @JvmOverloads constructor(
    val path: File,
    val access: WorkspacePermission,
    val protectGit: Boolean = true,
) {
    val writable: Boolean get() = access.writable
}

/** One folder the sandbox exposes: the real path and whether the folder is writable/protected. */
data class SandboxMount(val target: String, val source: File, val writable: Boolean, val protectGit: Boolean = true)

/**
 * What one command may do.
 *
 * The host names the real working folder, the folders it may write, the mounts it exposes, the
 * folders it must hide from both reads and writes, the scratch folder and the environment. It never
 * derives an identity, edits an ACL, or knows where staging lives; those belong to the one
 * [WorkspaceSandbox] the platform provides.
 */
data class SandboxPolicy(
    val cwd: File,
    val writableRoots: List<File>,
    val mounts: List<SandboxMount>,
    val excluded: List<File>,
    val hiddenRoots: List<File> = emptyList(),
    val scratch: File,
    val environment: Map<String, String>,
    /** Absent means the command has no runtime limit; only explicit direct calls set a limit. */
    val timeoutMillis: Long? = null,
    /** A full-permission primary workspace keeps the same run entry but drops sandbox restrictions. */
    val fullAccess: Boolean = false,
    /** The sandbox state root holding the reconcile manifest; Windows maps requested paths to its roots. */
    val stateRoot: File? = null,
    /** The packaged card CLI directory the command's PATH needs; null when cards are off. */
    val cardBin: File? = null,
    val onSupervisorStarted: ((Long) -> Unit)? = null,
)

/**
 * The host side of the one-time card channel. [cli] is the `reduction` CLI text a read-restricting
 * sandbox writes next to the command; HTTP sandboxes ignore it.
 */
data class SandboxCardChannel(
    val token: String,
    val cli: String? = null,
    val dispatch: (JSONObject) -> JSONObject,
)

/** The command's own outcome; the host adds the kind and the directory it asked for. */
data class SandboxResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
    val cancelled: Boolean,
    val processTreeExited: Boolean,
    val supervisorPid: Long,
    val observedPids: List<Long>,
    val timedOut: Boolean,
    /** Monotonic time the host first read a positive byte from the command's pipes; null if it wrote none. */
    val firstOutputAtNanos: Long? = null,
)

/** The sandbox stopped a running command because the authorization changed under it. */
class SandboxGuardFailure(
    val result: SandboxResult,
    cause: Throwable,
) : RuntimeException(cause.message, cause)

/**
 * The one way a command reaches a sandbox.
 *
 * [reconcile] applies the saved authorization once, on startup or a settings change; [run]
 * executes one command and returns the command's own exit code and bounded output. Neither the
 * Shell, the Git check nor a directory check prepares the command path separately, so the first
 * command costs the same as the next.
 *
 * Both platforms make the whole disk readable except the application's own hidden roots; writes
 * are limited to the authorized writable folders. A full-permission primary workspace is one policy
 * value on the same [run] entry, not a second execution path.
 */
interface WorkspaceSandbox {
    /** The path [hostDirectory] has when the command runs. */
    fun commandDirectory(hostDirectory: File): String

    /** Apply the saved authorization. A sandbox that mounts read/write per command does nothing. */
    fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>)

    fun run(
        policy: SandboxPolicy,
        argv: List<String>,
        signal: CancelSignal,
        channel: SandboxCardChannel? = null,
        stillAuthorized: () -> Unit = {},
    ): SandboxResult
}
