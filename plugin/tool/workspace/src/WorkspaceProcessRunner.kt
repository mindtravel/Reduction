package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.platform.PlatformPaths
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRefused
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One sandbox mount: the sandbox name and the real folder it exposes. */
data class WorkspaceMountRequest(val path: String, val source: File, val writable: Boolean)

/** One card channel. The host dispatches a frame and returns the reply the CLI prints. */
data class WorkspaceCardChannel(val name: String, val token: String, val dispatch: (JSONObject) -> JSONObject)

/**
 * The single native runner shared by the worker Shell and the directory checks.
 *
 * It sends one request to the platform supervisor for an authorization control operation and
 * then one for the command. The helper's stdout/stderr are the command's pipes and its exit
 * code is the command's exit code; a command that never started is a reserved exit code with a
 * structured stderr line. The host alone caps output at [OUTPUT_LIMIT_BYTES] per stream.
 */
class WorkspaceProcessRunner(
    private val platform: PlatformPaths,
    private val recordResult: (WorkspaceCommandResult) -> Unit,
    private val supervisor: WorkspaceCommandSupervisor,
    private val recordTransport: (JSONObject) -> Unit = {},
) {
    fun execute(kind: String, directory: String, argv: List<String>, environment: Map<String, String>,
                signal: CancelSignal, timeout: Long, access: WorkspaceCommandAccess): WorkspaceCommandResult {
        signal.ensureActive()
        access.checkCurrent()
        val cwd = platform.localPath(directory).toPath().toRealPath()
        require(Files.isDirectory(cwd, NOFOLLOW_LINKS)) { "Workspace cwd is not a directory" }
        val mounts = access.mounts.map { mount ->
            val path = mount.directory.toPath().toAbsolutePath().normalize().let { path ->
                require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) { "Command mount must be a real directory" }
                path
            }
            WorkspaceMountRequest(path.toString(), path.toFile(), mount.writable)
        }.sortedBy { it.source.path }
        require(mounts.isNotEmpty() && mounts.any { cwd.startsWith(it.source.toPath()) }) { "Command cwd is outside its approved mounts" }
        require(mounts.map { it.source.path }.distinct().size == mounts.size) { "Duplicate command mount" }
        val excluded = access.excluded.map { file -> file.canonicalFile }
        val identity = (access.identityRoot ?: cwd.toFile()).canonicalFile
        // Upstream infra/environment.ts documents DSH's credential-shaped name filter.
        val env = (access.environment + environment).filterKeys { name ->
            require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
            !Regex("KEY|PASSWORD|SECRET|TOKEN", RegexOption.IGNORE_CASE).containsMatchIn(name)
        }.also { values -> require(values.values.none { it.contains('\u0000') }) }
        return run(kind, identity, mounts, excluded, cwd.toString(), argv, env, signal, timeout,
            access.stateRoot, null, access.checkCurrent, null, null)
    }

    /** Run a logical Shell command in [cwd] (for example /workspace) with the mount names the command uses. */
    fun executeShell(kind: String, identity: File, mounts: List<WorkspaceMountRequest>, excluded: List<File>,
                     cwd: String, argv: List<String>, environment: Map<String, String>, signal: CancelSignal,
                     timeout: Long, stateRoot: File?, channel: WorkspaceCardChannel?, checkCurrent: () -> Unit,
                     onStarted: (() -> Unit)?, onAuthorizing: (() -> Unit)?): WorkspaceCommandResult =
        run(kind, identity.canonicalFile, mounts, excluded, cwd, argv, environment, signal, timeout,
            stateRoot, channel, checkCurrent, onStarted, onAuthorizing)

    private fun run(kind: String, identity: File, mounts: List<WorkspaceMountRequest>, excluded: List<File>,
                    cwd: String, argv: List<String>, environment: Map<String, String>, signal: CancelSignal,
                    timeout: Long, stateRoot: File?, channel: WorkspaceCardChannel?, checkCurrent: () -> Unit,
                    onStarted: (() -> Unit)?, onAuthorizing: (() -> Unit)?): WorkspaceCommandResult {
        signal.ensureActive()
        checkCurrent()
        onStarted?.invoke()
        onAuthorizing?.invoke()
        authorize(identity, mounts, excluded, stateRoot, signal, checkCurrent)
        checkCurrent(); signal.ensureActive()
        val cards = channel?.let { serveCards(it, identity) }
        val process = try {
            supervisor.start()
        } catch (failure: Exception) {
            cards?.close()
            throw WorkspaceCommandRefused("executor_unavailable", null,
                "无法启动受限 Bash：${failure.message}")
        }
        val stdout = Capture(process.inputStream, OUTPUT_LIMIT_BYTES)
        val stderr = Capture(process.errorStream, OUTPUT_LIMIT_BYTES)
        val began = System.nanoTime()
        var cancelled = false
        var timedOut = false
        var checkFailure: Throwable? = null
        try {
            val payload = JSONObject()
                .put("op", "execute")
                .put("identity", identity.path)
                .put("mounts", JSONArray(mounts.map { mount ->
                    JSONObject().put("path", mount.path).put("source", mount.source.path).put("writable", mount.writable)
                }))
                .put("excluded", JSONArray(excluded.map { it.path }))
                .put("cwd", cwd)
                .put("argv", JSONArray(argv))
                .put("environment", JSONObject(environment))
                .put("timeoutMs", timeout)
                .put("outputLimitBytes", OUTPUT_LIMIT_BYTES)
                .apply { stateRoot?.let { put("stateRoot", it.canonicalPath) } }
                .apply { channel?.let { put("callback", JSONObject().put("kind", "pipe")
                    .put("name", it.name).put("token", it.token)) } }
            try {
                process.outputStream.write((payload.toString() + "\n").toByteArray(UTF_8))
                process.outputStream.flush()
            } catch (failure: IOException) {
                throw WorkspaceCommandRefused("executor_unavailable", null,
                    "受限 Bash 通道中断：${failure.message}")
            }
            val deadline = began + TimeUnit.SECONDS.toNanos(timeout.coerceAtLeast(1))
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                if (signal.isCancelled) { cancelled = true; break }
                if (System.nanoTime() >= deadline) { timedOut = true; break }
                try { checkCurrent() } catch (failure: Throwable) { checkFailure = failure; break }
            }
            if (cancelled || timedOut || checkFailure != null) {
                // Closing stdin lets the helper release its drive and temp tree before it exits;
                // the kill below still guarantees the whole tree is gone.
                runCatching { process.outputStream.close() }
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
                process.waitFor()
            }
            stdout.join(); stderr.join()
        } finally {
            cards?.close()
            runCatching { process.outputStream.close() }
            if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
            stdout.join(); stderr.join()
        }
        val exit = process.exitValue()
        val out = stdout.text()
        val err = stderr.text()
        val refused = if (exit == PREPARE_EXIT) parseRefusal(stderr.bytes()) else null
        if (refused != null) throw refused
        checkFailure?.let { throw it }
        val pid = process.pid()
        val result = WorkspaceCommandResult(kind, cwd, exit, out, err,
            stdout.truncated, stderr.truncated, cancelled || timedOut, true, pid, listOf(pid), timedOut)
        recordTransport(JSONObject().put("kind", kind).put("argv", JSONArray(argv)).put("cwd", cwd)
            .put("launcherExit", exit).put("stdoutPrefix", out.take(4096)).put("stderrPrefix", err.take(4096)))
        recordResult(result)
        if (cancelled || timedOut) throw WorkspaceCommandCancelled(result)
        accessCheckAfter(checkCurrent, signal)
        return result
    }

    private fun authorize(identity: File, mounts: List<WorkspaceMountRequest>, excluded: List<File>,
                          stateRoot: File?, signal: CancelSignal, checkCurrent: () -> Unit) {
        val process = try {
            supervisor.start()
        } catch (failure: Exception) {
            throw WorkspaceCommandRefused("executor_unavailable", null,
                "无法启动受限 Bash：${failure.message}")
        }
        val stdout = Capture(process.inputStream, OUTPUT_LIMIT_BYTES)
        val stderr = Capture(process.errorStream, OUTPUT_LIMIT_BYTES)
        try {
            val payload = JSONObject()
                .put("op", "authorize")
                .put("identity", identity.path)
                .put("mounts", JSONArray(mounts.map { mount ->
                    JSONObject().put("path", mount.path).put("source", mount.source.path).put("writable", mount.writable)
                }))
                .put("excluded", JSONArray(excluded.map { it.path }))
                .apply { stateRoot?.let { put("stateRoot", it.canonicalPath) } }
            try {
                process.outputStream.write((payload.toString() + "\n").toByteArray(UTF_8))
                process.outputStream.flush()
            } catch (failure: IOException) {
                throw WorkspaceCommandRefused("executor_unavailable", null,
                    "受限 Bash 通道中断：${failure.message}")
            }
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                if (signal.isCancelled) { process.destroyForcibly(); signal.ensureActive() }
                checkCurrent()
            }
            stdout.join(); stderr.join()
        } finally {
            runCatching { process.outputStream.close() }
            if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
            stdout.join(); stderr.join()
        }
        if (process.exitValue() != 0) {
            parseRefusal(stderr.bytes())?.let { throw it }
            val detail = String(stderr.bytes(), UTF_8).trim().ifEmpty { "授权文件夹失败" }
            throw WorkspaceCommandRefused("authorize_failed", identity.path, detail)
        }
    }

    private fun accessCheckAfter(checkCurrent: () -> Unit, signal: CancelSignal) {
        checkCurrent(); signal.ensureActive()
    }

    /** A separate helper process owns the sandbox pipe and relays each one-shot request over its stdio. */
    private fun serveCards(channel: WorkspaceCardChannel, identity: File): AutoCloseable? {
        val server = try { supervisor.start() } catch (_: Exception) { return null }
        val ready = java.util.concurrent.CountDownLatch(1)
        val worker = thread(name = "workspace-card-channel", isDaemon = true) {
            try {
                val input = server.inputStream.bufferedReader(UTF_8)
                val output = server.outputStream.bufferedWriter(UTF_8)
                output.write(JSONObject().put("op", "card-server").put("identity", identity.path)
                    .put("callback", JSONObject().put("kind", "pipe").put("name", channel.name).put("token", channel.token))
                    .toString())
                output.write("\n"); output.flush()
                if (input.readLine() == null) return@thread
                ready.countDown()
                while (true) {
                    val line = input.readLine() ?: break
                    val frame = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    val allowed = frame.optString("token") == channel.token
                    val reply = if (!allowed) JSONObject().put("ok", false).put("text", "unauthorized") else runCatching {
                        frame.remove("token"); channel.dispatch(frame)
                    }.getOrElse { JSONObject().put("ok", false).put("text", it.message.orEmpty()) }
                    output.write(reply.toString() + "\n"); output.flush()
                }
            } catch (_: Exception) {
            } finally {
                ready.countDown()
                runCatching { server.destroyForcibly() }
                runCatching { server.waitFor() }
            }
        }
        ready.await(15, TimeUnit.SECONDS)
        return AutoCloseable {
            runCatching { server.destroyForcibly() }
            worker.interrupt()
        }
    }

    private fun parseRefusal(stderr: ByteArray): WorkspaceCommandRefused? {
        val text = String(stderr, UTF_8)
        val line = text.lineSequence().lastOrNull { it.isNotBlank() } ?: return null
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return null
        if (json.optString("stage") != "prepare") return null
        val message = json.optString("message").ifBlank { "受限 Bash 未启动" }
        return WorkspaceCommandRefused(json.optString("code").ifBlank { "prepare_failed" },
            json.optString("path").takeIf { it.isNotBlank() }, message)
    }

    private class Capture(input: InputStream, private val maximum: Int) {
        private val bytes = java.io.ByteArrayOutputStream()
        @Volatile var truncated = false
        private var error: Throwable? = null
        private val thread = thread(isDaemon = true, name = "workspace-command-output") {
            try {
                input.use { stream ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = stream.read(buffer); if (count < 0) break
                        val keep = minOf(count, maximum - bytes.size()); if (keep > 0) bytes.write(buffer, 0, keep)
                        if (keep < count) truncated = true
                    }
                }
            } catch (failure: Throwable) { error = failure }
        }
        fun join() { thread.join(10000); check(!thread.isAlive) { "Command output reader did not exit" }; error?.let { throw IllegalStateException("Command output failed", it) } }
        fun text() = bytes.toString(UTF_8.name())
        fun bytes(): ByteArray = bytes.toByteArray()
    }

    companion object {
        /** stdout and stderr are each capped here; every other layer passes this value down. */
        const val OUTPUT_LIMIT_BYTES = 1048576
        private const val PREPARE_EXIT = 125
    }
}
