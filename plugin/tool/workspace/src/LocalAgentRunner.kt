package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.model.LocalAgentEnvironment
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import org.json.JSONObject

interface LocalAgentProgram {
    val id: String
    val label: String
    fun arguments(task: String): List<String>
    fun check(executable: File): LocalAgentCheck
}

sealed interface LocalAgentCheck {
    data class Direct(val ready: (File) -> Boolean) : LocalAgentCheck
    data class Command(val arguments: List<String>, val accepts: (WorkspaceCommandResult) -> Boolean) : LocalAgentCheck
}

enum class LocalAgent(override val label: String) : LocalAgentProgram {
    CLAUDE("Claude Code"), DSH("dsh");

    override val id get() = name
    fun executable(env: Map<String,String>): File? = LocalAgentEnvironment.executable(name, env)

    companion object {
        fun enabled(project: String, env: Map<String,String>) = LocalAgentEnvironment.enabled(project, env)
    }

    override fun arguments(task: String): List<String> = when (this) {
        CLAUDE -> listOf("--print", "--permission-mode", "manual", "--", task)
        DSH -> listOf("--profile", "headless", task)
    }

    internal fun checkArguments() = when (this) {
        CLAUDE -> listOf("auth", "status", "--json")
        DSH -> listOf("--profile", "headless", "--help")
    }

    internal fun accepts(result: WorkspaceCommandResult): Boolean {
        if (result.exitCode != 0 || !result.processTreeExited || result.stdoutTruncated || result.stderrTruncated)
            return false
        return when (this) {
            CLAUDE -> runCatching { JSONObject(result.stdout).opt("loggedIn") == true }.getOrDefault(false)
            DSH -> true
        }
    }

    override fun check(executable: File): LocalAgentCheck = LocalAgentCheck.Command(checkArguments(), ::accepts)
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
    private val agent: LocalAgentProgram,
    private val executable: File,
    private val authorized: () -> Boolean
) {
    fun run(task: String, signal: CancelSignal, timeoutSeconds: Long?, checkInstallation: Boolean = false,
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
            require(timeoutSeconds == null || timeoutSeconds >= 1L)
            require(executable.isAbsolute && executable.isFile && executable.canExecute())
            val program=executable.canonicalFile
            require(!program.toPath().startsWith(root))
            checkGrant()
            // A private runner leaves command arguments, reasoning and credentials out of transport logs.
            val runner=WorkspaceProcessRunner(sandbox,{ recorded=it })
            fun execute(args: List<String>, seconds: Long?, callback: ((Long) -> Unit)?) =
                runner.executeShell("local-agent", listOf(WorkspaceMountRequest(root.toString(),root.toFile(),true)),
                    access.excluded,sandbox.commandDirectory(root.toFile()),listOf(program.path)+args,
                    emptyMap(),signal,seconds,null,null,::checkGrant,callback)
            if (checkInstallation) {
                when (val check = agent.check(executable)) {
                    is LocalAgentCheck.Direct -> if (!check.ready(executable)) return result(LocalAgentState.REFUSED)
                    is LocalAgentCheck.Command -> {
                        val probe = execute(check.arguments, 10, null)
                        if (!check.accepts(probe)) return result(LocalAgentState.REFUSED)
                        recorded = null
                        checkGrant()
                    }
                }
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
