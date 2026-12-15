package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxGuardFailure
import com.mindtravel.reduction.runtime.workspace.SandboxMount
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CancellationException

/** One sandbox mount: the real path it exposes, the real folder and whether writes/.git are protected. */
data class WorkspaceMountRequest(
    val path: String,
    val source: File,
    val writable: Boolean,
    val protectGit: Boolean = true,
)

/** One card channel. The host answers a one-shot request and returns the reply the CLI prints. */
data class WorkspaceCardChannel(val name: String, val token: String, val cli: String?,
                                val dispatch: (JSONObject) -> JSONObject)

/**
 * The single runner shared by the worker Shell and the directory checks.
 *
 * It only builds the policy — real working folder, writable and read-only roots, named mounts,
 * scratch, environment and deadline — and hands it to the platform's one [WorkspaceSandbox]. The
 * sandbox's helper owns identity, ACLs and the process tree; its exit code is the command's exit
 * code. The host alone caps output and records the outcome.
 */
class WorkspaceProcessRunner(
    private val sandbox: WorkspaceSandbox,
    private val recordResult: (WorkspaceCommandResult) -> Unit,
    private val recordTransport: (JSONObject) -> Unit = {},
) {
    fun execute(kind: String, directory: String, argv: List<String>, environment: Map<String, String>,
                signal: CancelSignal, timeout: Long, access: WorkspaceCommandAccess): WorkspaceCommandResult {
        signal.ensureActive()
        access.checkCurrent()
        val cwd = File(directory).toPath().toRealPath()
        require(Files.isDirectory(cwd, NOFOLLOW_LINKS)) { "Workspace cwd is not a directory" }
        val mounts = access.mounts.map { mount ->
            val path = mount.directory.toPath().toAbsolutePath().normalize().let { path ->
                require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) { "Command mount must be a real directory" }
                path
            }
            SandboxMount(path.toString(), path.toFile(), mount.writable, mount.protectGit)
        }.sortedBy { it.source.path }
        require(mounts.isNotEmpty() && mounts.any { cwd.startsWith(it.source.toPath()) }) { "Command cwd is outside its approved mounts" }
        require(mounts.map { it.source.path }.distinct().size == mounts.size) { "Duplicate command mount" }
        val writable = mounts.filter { it.writable }.map { it.source.canonicalFile }
        val policy = SandboxPolicy(
            cwd = cwd.toFile(),
            writableRoots = writable,
            mounts = mounts,
            excluded = access.excluded.map { it.canonicalFile },
            hiddenRoots = access.hiddenRoots.map { it.canonicalFile },
            scratch = (writable.firstOrNull() ?: cwd.toFile()).resolve(".reduction-tmp"),
            environment = sandboxEnvironment(access.environment + environment),
            timeoutMillis = timeout,
            fullAccess = access.fullAccess,
            stateRoot = access.stateRoot,
            cardBin = access.stateRoot?.let { File(it, "bin") },
        )
        return complete(kind, cwd.toString(), policy, argv, signal, null, access.checkCurrent)
    }

    /** Run a Shell command in [cwd] with the named mounts the command sees; null [timeout] means no limit. */
    fun executeShell(kind: String, mounts: List<WorkspaceMountRequest>, excluded: List<File>, cwd: String,
                     argv: List<String>, environment: Map<String, String>, signal: CancelSignal,
                     timeout: Long?, stateRoot: File?, channel: WorkspaceCardChannel?, checkCurrent: () -> Unit,
                     onStarted: ((Long) -> Unit)?, fullAccess: Boolean = false,
                     scratchRoot: File? = null, hiddenRoots: List<File> = emptyList()): WorkspaceCommandResult {
        val named = mounts.map { mount -> SandboxMount(mount.path, mount.source, mount.writable, mount.protectGit) }
        val writable = named.filter { it.writable }.map { it.source }
        require(writable.isNotEmpty()) { "命令没有可写工作目录" }
        val scratchBase = scratchRoot ?: writable.first()
        val policy = SandboxPolicy(
            cwd = File(cwd),
            writableRoots = writable,
            mounts = named,
            excluded = excluded.map { it.canonicalFile },
            hiddenRoots = hiddenRoots.map { it.canonicalFile },
            scratch = scratchBase.resolve(".reduction-tmp"),
            environment = sandboxEnvironment(environment),
            timeoutMillis = timeout?.let { java.util.concurrent.TimeUnit.SECONDS.toMillis(it) },
            fullAccess = fullAccess,
            stateRoot = stateRoot,
            onSupervisorStarted = onStarted,
            cardBin = stateRoot?.let { File(it, "bin") },
        )
        val cards = channel?.let { SandboxCardChannel(it.token, it.cli, it.dispatch) }
        return complete(kind, cwd, policy, argv, signal, cards, checkCurrent)
    }

    private fun complete(kind: String, directory: String, policy: SandboxPolicy, argv: List<String>,
                         signal: CancelSignal, channel: SandboxCardChannel?, checkCurrent: () -> Unit): WorkspaceCommandResult {
        val result = try {
            sandbox.run(policy, argv, signal, channel, checkCurrent)
        } catch (failure: SandboxGuardFailure) {
            finish(kind, directory, failure.result, argv, checkCurrent, signal)
            throw failure.cause ?: failure
        }
        return finish(kind, directory, result, argv, checkCurrent, signal)
    }

    private fun finish(kind: String, directory: String, result: com.mindtravel.reduction.runtime.workspace.SandboxResult,
                       argv: List<String>, checkCurrent: () -> Unit, signal: CancelSignal): WorkspaceCommandResult {
        fun outcome(cancelled: Boolean) = WorkspaceCommandResult(kind, directory, result.exitCode, result.stdout,
            result.stderr, result.stdoutTruncated, result.stderrTruncated, cancelled, result.processTreeExited,
            result.supervisorPid, result.observedPids, result.timedOut, result.firstOutputAtNanos)
        fun record(outcome: WorkspaceCommandResult) {
            recordTransport(JSONObject().put("kind", kind).put("argv", JSONArray(argv)).put("cwd", directory)
                .put("launcherExit", result.exitCode).put("stdoutPrefix", result.stdout.take(4096))
                .put("stderrPrefix", result.stderr.take(4096)))
            recordResult(outcome)
        }
        // The stopped command's result is the one built after both pipes reached EOF, so a
        // cancellation carries the output the command actually wrote instead of a bare stop.
        if (result.cancelled || result.timedOut || signal.isCancelled) {
            val stopped = outcome(cancelled = true)
            record(stopped)
            throw WorkspaceCommandCancelled(stopped)
        }
        val completed = outcome(cancelled = false)
        try {
            checkCurrent()
        } catch (cancelled: CancellationException) {
            val stopped = outcome(cancelled = true)
            record(stopped)
            throw WorkspaceCommandCancelled(stopped)
        } catch (failure: Throwable) {
            record(completed)
            throw failure
        }
        record(completed)
        return completed
    }

    private fun sandboxEnvironment(source: Map<String, String>): Map<String, String> = source.filterKeys { name ->
        require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
        !Regex("KEY|PASSWORD|SECRET|TOKEN", RegexOption.IGNORE_CASE).containsMatchIn(name)
    }.also { values -> require(values.values.none { it.contains('\u0000') }) }
}
