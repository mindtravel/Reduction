package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import org.json.JSONObject

enum class LocalAgent(val label: String) {
    CODEX("Codex CLI"), CLAUDE("Claude Code"), DSH("dsh");

    fun executable(env: Map<String,String>): File? {
        val file = env["REDUCTION_${name}_EXE"]?.let(::File) ?: return null
        return file.takeIf {
            it.isAbsolute && it.name.equals("$name.exe",ignoreCase=true) &&
                it.isFile && it.canExecute() && it.canonicalFile == it
        }
    }

    companion object {
        fun enabled(project: String, env: Map<String,String>) =
            project.isNotBlank() && project != "*" && project == env["REDUCTION_LOCAL_AGENT_PROJECT"]
    }

    internal fun arguments(task: String): List<String> = when (this) {
        CODEX -> listOf("exec", "--sandbox", "workspace-write", "--", task)
        CLAUDE -> listOf("--print", "--permission-mode", "manual", "--", task)
        DSH -> listOf("--profile", "headless", task)
    }

    internal fun checkArguments() = when (this) {
        CODEX -> listOf("login", "status")
        CLAUDE -> listOf("auth", "status", "--json")
        DSH -> listOf("--profile", "headless", "--help")
    }

    internal fun accepts(result: WorkspaceCommandResult): Boolean {
        if (result.exitCode != 0 || !result.processTreeExited || result.stdoutTruncated || result.stderrTruncated)
            return false
        return when (this) {
            CODEX -> (result.stderr.lineSequence() + result.stdout.lineSequence())
                .any { it.trim() == "Logged in using ChatGPT" }
            CLAUDE -> runCatching { JSONObject(result.stdout).opt("loggedIn") == true }.getOrDefault(false)
            DSH -> result.stdout.lineSequence().any { it.startsWith("Usage: dsh --profile headless ") }
        }
    }
}

enum class LocalAgentState { REFUSED, REVIEW, FAILED, STOPPED, REVOKED, TIMEOUT, UNKNOWN }

class LocalAgentReceipt(val state: LocalAgentState, val exitCode: Int? = null, val output: String = "")

/**
 * Bound by the host to a trusted CLI installation and one isolated ticket directory.
 * The only model-supplied argument is task text. The grant callback must be a cheap,
 * live check for this CLI, account, ticket and requested write permission.
 */
class LocalAgentRunner(
    private val sandbox: WorkspaceSandbox,
    private val directory: File,
    private val access: WorkspaceCommandAccess,
    private val agent: LocalAgent,
    private val executable: File,
    private val authorized: () -> Boolean
) {
    fun run(task: String, signal: CancelSignal, timeoutSeconds: Long, checkInstallation: Boolean = false,
            onStarted: (Long) -> Unit): LocalAgentReceipt {
        val root = directory.toPath().toAbsolutePath().normalize()
        var started = false
        var recorded: WorkspaceCommandResult? = null
        fun result(state: LocalAgentState): LocalAgentReceipt {
            val command = recorded
            if (started && command?.processTreeExited != true || command?.processTreeExited == false)
                return LocalAgentReceipt(LocalAgentState.UNKNOWN)
            return LocalAgentReceipt(state, command?.exitCode,
                if (state == LocalAgentState.REVIEW) command?.stdout.orEmpty() else "")
        }
        fun checkGrant() {
            signal.ensureActive()
            access.checkCurrent()
            check(authorized())
            check(root.parent != null && Files.isDirectory(root,NOFOLLOW_LINKS) && root.toRealPath()==root)
            check(access.mounts.any { it.writable && it.directory.toPath().toAbsolutePath().normalize()==root })
            check(access.excluded.none { root.startsWith(it.canonicalFile.toPath()) })
        }
        return try {
            require(task.isNotBlank() && task.length <= 8192 && !task.trimStart().startsWith('-') && '\u0000' !in task)
            require(timeoutSeconds in 1L..300L)
            require(executable.isAbsolute && executable.isFile && executable.canExecute())
            val program=executable.canonicalFile
            require(!program.toPath().startsWith(root))
            checkGrant()
            // A private runner leaves command arguments, reasoning and credentials out of transport logs.
            val runner=WorkspaceProcessRunner(sandbox,{ recorded=it })
            fun execute(args: List<String>, seconds: Long, callback: ((Long) -> Unit)?) =
                runner.executeShell("local-agent", listOf(WorkspaceMountRequest("/workspace",root.toFile(),true)),
                    access.excluded,sandbox.commandDirectory(root.toFile()),listOf(program.path)+args,
                    emptyMap(),signal,seconds,null,null,::checkGrant,callback)
            if (checkInstallation) {
                val probe = execute(agent.checkArguments(), 10, null)
                if (!agent.accepts(probe)) return result(LocalAgentState.REFUSED)
                recorded = null
                checkGrant()
            }
            val command=execute(agent.arguments(task),timeoutSeconds) { pid ->
                started=true
                onStarted(pid)
            }
            result(if(command.exitCode==0 && !command.stdoutTruncated && command.stdout.isNotBlank())
                LocalAgentState.REVIEW else LocalAgentState.FAILED)
        } catch (stop: WorkspaceCommandCancelled) {
            result(if(stop.result.timedOut) LocalAgentState.TIMEOUT else LocalAgentState.STOPPED)
        } catch (_: Exception) {
            result(if(started) LocalAgentState.REVOKED else LocalAgentState.REFUSED)
        }
    }
}
