package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject
import java.io.File

/** One authorized folder and whether the sandbox may write inside it. */
data class AuthorizedRoot @JvmOverloads constructor(
    val path: File, val writable: Boolean, val draftParent: Boolean = false,
)

/** Platforms with per-directory grants bind the draft once, when its owning ticket is verified. */
fun interface WorkspaceDraftRegistrar {
    fun registerDraft(directory: File)
}

/** One folder the sandbox exposes: the name the command sees and the real folder on disk. */
data class SandboxMount(val target: String, val source: File, val writable: Boolean)

/**
 * What one command may do.
 *
 * The host names the real working folder, the folders it may write, the folders it only reads,
 * the named layout a read-restricting sandbox exposes, the folders it must hide, the scratch
 * folder and the environment. It never derives an identity, edits an ACL, or knows where staging
 * lives; those belong to the one [WorkspaceSandbox] the platform provides.
 */
data class SandboxPolicy(
    val cwd: File,
    val writableRoots: List<File>,
    val readOnlyRoots: List<File>,
    val mounts: List<SandboxMount>,
    val excluded: List<File>,
    val scratch: File,
    val environment: Map<String, String>,
    val timeoutMillis: Long,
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
 * Reads are the signed-in user's on Windows and bounded by the named mounts on Linux; that is the
 * only intentional difference between the two implementations.
 */
interface WorkspaceSandbox {
    /** True when reads are limited to [SandboxPolicy.mounts] (Linux); false means the whole disk is readable. */
    val readsRestricted: Boolean

    /** The path [hostDirectory] has when the command runs (the real path, or `/workspace`). */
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
