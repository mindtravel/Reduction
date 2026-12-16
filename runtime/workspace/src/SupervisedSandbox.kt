package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import com.mindtravel.reduction.runtime.process.ChildProcesses
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The one-time card endpoint a command's CLI reaches; [location] is a URL or a Unix socket path. */
interface SandboxCardServer : AutoCloseable {
    val location: String
    val token: String
    /** The `reduction` CLI text a read-restricting sandbox writes beside the command. */
    val cli: String? get() = null
    /** Answer any queued card request on the calling thread (the shell's own invocation). */
    fun pump() {}
}

/**
 * The process lifecycle every sandbox shares: start the native helper, feed it one request, read
 * the command's two pipes, stop the tree on cancel/timeout/revocation, and turn 125 + a prepare
 * line into a refusal. The platform supplies only the request bytes and the card transport.
 */
class SupervisedSandbox(
    private val startProcess: () -> Process,
    private val serveCards: ((SandboxCardChannel) -> SandboxCardServer?)? = null,
    private val encode: (SandboxPolicy, List<String>, SandboxCardServer?) -> JSONObject,
) {
    fun run(
        policy: SandboxPolicy,
        argv: List<String>,
        signal: CancelSignal,
        channel: SandboxCardChannel?,
        stillAuthorized: () -> Unit,
    ): SandboxResult {
        signal.ensureActive()
        stillAuthorized()
        signal.ensureActive()
        val cards = channel?.let { serveCards?.invoke(it) }
        val process = try {
            ChildProcesses.register(WorkspaceStageProbe.measure("shell.supervisor") { startProcess() })
        } catch (failure: Exception) {
            cards?.close()
            throw WorkspaceCommandRefused("executor_unavailable", null, "无法启动受限 Bash：${failure.message}")
        }
        val began = System.nanoTime()
        val firstOutput = java.util.concurrent.atomic.AtomicLong(0L)
        val noteFirstOutput = {
            val now = System.nanoTime()
            if (firstOutput.compareAndSet(0L, now)) WorkspaceStageProbe.record("shell.firstOutput", now - began)
        }
        val stdout = Capture(process.inputStream, noteFirstOutput)
        val stderr = Capture(process.errorStream, noteFirstOutput)
        var cancelled = false
        var timedOut = false
        var guardFailure: Throwable? = null
        try {
            policy.onSupervisorStarted?.invoke(process.pid())
            signal.ensureActive()
            val payload = encode(policy, argv, cards)
            try {
                process.outputStream.write((payload.toString() + "\n").toByteArray(UTF_8))
                process.outputStream.flush()
            } catch (failure: IOException) {
                throw WorkspaceCommandRefused("executor_unavailable", null, "受限 Bash 通道中断：${failure.message}")
            }
            val deadline = policy.timeoutMillis?.let { began + TimeUnit.MILLISECONDS.toNanos(it.coerceAtLeast(1)) }
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                cards?.pump()
                if (signal.isCancelled) { cancelled = true; break }
                if (deadline != null && System.nanoTime() >= deadline) { timedOut = true; break }
                try { stillAuthorized() } catch (failure: Throwable) {
                    // A cancellation that lands while the authorization is being rechecked is
                    // still a cancellation, not a revoked grant. Read the pipes to EOF below and
                    // keep everything the command wrote before the stop.
                    if (signal.isCancelled) cancelled = true else guardFailure = failure
                    break
                }
            }
            if (cancelled || timedOut || guardFailure != null) {
                // Closing stdin releases a helper that watches it; SIGTERM lets the Linux
                // supervisor stop the command tree gracefully. The kill below guarantees exit.
                runCatching { process.outputStream.close() }
                if (!process.waitFor(4, TimeUnit.SECONDS)) process.destroyForcibly()
                process.waitFor()
            }
            cards?.pump()
            stdout.join(); stderr.join()
        } finally {
            cards?.close()
            runCatching { process.outputStream.close() }
            if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
            stdout.join(); stderr.join()
            ChildProcesses.unregister(process)
        }
        val rawExit = process.exitValue()
        if (rawExit == PREPARE_EXIT && !cancelled && !timedOut) parseRefusal(stderr.bytes())?.let { throw it }
        val exit = if (timedOut) TIMEOUT_EXIT else rawExit
        val pid = process.pid()
        val result = SandboxResult(
            exitCode = exit,
            stdout = stdout.text(),
            stderr = stderr.text(),
            stdoutTruncated = stdout.truncated,
            stderrTruncated = stderr.truncated,
            cancelled = cancelled || timedOut,
            processTreeExited = true,
            supervisorPid = pid,
            observedPids = listOf(pid),
            timedOut = timedOut,
            firstOutputAtNanos = firstOutput.get().takeIf { it != 0L },
        )
        guardFailure?.let { throw SandboxGuardFailure(result, it) }
        return result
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

    private class Capture(input: InputStream, private val firstByte: () -> Unit = {}) {
        private val bytes = ByteArrayOutputStream()
        @Volatile var truncated = false
        private var error: Throwable? = null
        private val thread = thread(isDaemon = true, name = "workspace-command-output") {
            try {
                input.use { stream ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = stream.read(buffer); if (count < 0) break
                        if (count > 0) firstByte()
                        val keep = minOf(count, OUTPUT_LIMIT_BYTES - bytes.size()); if (keep > 0) bytes.write(buffer, 0, keep)
                        if (keep < count) truncated = true
                    }
                }
            } catch (failure: Throwable) { error = failure }
        }
        fun join() {
            thread.join(10000)
            check(!thread.isAlive) { "Command output reader did not exit" }
            error?.let { throw IllegalStateException("Command output failed", it) }
        }
        fun text() = bytes.toString(UTF_8.name())
        fun bytes(): ByteArray = bytes.toByteArray()
    }

    companion object {
        /** stdout and stderr are each capped here; every other layer passes this value down. */
        const val OUTPUT_LIMIT_BYTES = 1048576
        private const val PREPARE_EXIT = 125
        private const val TIMEOUT_EXIT = 124
    }
}
