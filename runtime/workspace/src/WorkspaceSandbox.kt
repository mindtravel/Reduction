package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject
import java.io.File

/** One authorized folder and whether the sandbox may write inside it. */
data class AuthorizedRoot(val path: File, val writable: Boolean)

/** One folder the sandbox exposes: the name the command sees and the real folder on disk. */
data class SandboxMount(val target: String, val source: File, val writable: Boolean)

/**
 * What one command may do.
 *
 * The host names the real working folder, the folders it may write, the folders it only reads,
 * the named layout a read-restricting sandbox exposes, the scratch folder and the environment.
 * It never derives an identity, edits an ACL, or knows where staging lives; those belong to the
 * one [WorkspaceSandbox] the platform provides.
 */
data class SandboxPolicy(
    val cwd: File,
    val writableRoots: List<File>,
    val readOnlyRoots: List<File>,
    val mounts: List<SandboxMount>,
    val scratch: File,
    val environment: Map<String, String>,
    val timeoutMillis: Long,
)

/** The reply the host's card CLI expects from one dispatched card command. */
data class SandboxCardChannel(val token: String, val dispatch: (JSONObject) -> JSONObject)

typealias SandboxResult = WorkspaceCommandResult

/**
 * The one way a command reaches a sandbox.
 *
 * [reconcile] applies the saved authorization once, on startup or a settings change; [run]
 * executes one command and returns the command's own exit code and bounded output. Neither the
 * Shell, the Git check nor a directory check prepares the command path separately, so the first
 * command costs the same as the next.
 *
 * Reads are the signed-in user's on Windows and bounded by the named mounts on Linux; that is
 * the only intentional difference between the two implementations.
 */
interface WorkspaceSandbox {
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
