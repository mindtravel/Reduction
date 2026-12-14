package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

internal data class McpProcessResult(
    val exitCode: Int,
    val json: JSONObject?,
    val standardOutput: String,
    val standardError: String,
    val cancelled: Boolean,
    val timedOut: Boolean,
    val processTreeExited: Boolean
)

/** The one execution entry for every MCP command: arguments on stdin, one JSON line back. */
internal class McpProcessRunner {
    fun run(command: List<String>, directory: File, input: JSONObject, signal: CancelSignal, timeoutMillis: Long): McpProcessResult {
        signal.ensureActive()
        val process = ProcessBuilder(command).directory(directory).start()
        val output = StringBuilder()
        val error = StringBuilder()
        val stdout = Thread({
            runCatching { process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { output.append(it.readText()) } }
        }, "mcp-process-stdout").apply { isDaemon = true; start() }
        val stderr = Thread({
            runCatching { process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { error.append(it.readText()) } }
        }, "mcp-process-stderr").apply { isDaemon = true; start() }
        val stopLock = Any()
        var stopped: Boolean? = null
        fun stop(): Boolean = synchronized(stopLock) {
            stopped?.let { return it }
            val descendants = process.descendants().toList().reversed()
            descendants.forEach { runCatching { it.destroyForcibly() } }
            runCatching { process.destroyForcibly() }
            val exited = runCatching { process.waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
            val descendantsExited = descendants.all { handle ->
                runCatching { handle.onExit().get(10, TimeUnit.SECONDS); !handle.isAlive }.getOrDefault(!handle.isAlive)
            }
            val value = exited && descendantsExited && process.toHandle().descendants().noneMatch { it.isAlive }
            stopped = value
            value
        }
        val hook = signal.onCancel { stop() }
        var cancelled = false
        var timedOut = false
        var treeExited = true
        try {
            runCatching {
                process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { it.write(input.toString()) }
            }
            val finished = process.waitFor(timeoutMillis.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            if (!finished) {
                timedOut = true
                treeExited = stop()
            }
            if (signal.isCancelled) {
                cancelled = true
                treeExited = stop() && treeExited
            }
        } finally {
            hook.close()
            if (process.isAlive) {
                treeExited = stop() && treeExited
            }
            stdout.join(5000)
            stderr.join(5000)
        }
        val exit = if (process.isAlive) -1 else process.exitValue()
        val parsed = runCatching {
            val line = output.toString().trim().lineSequence().lastOrNull { it.isNotBlank() }
            line?.let(::JSONObject)
        }.getOrNull()
        return McpProcessResult(
            exitCode = exit,
            json = parsed,
            standardOutput = output.toString(),
            standardError = error.toString(),
            cancelled = cancelled || timedOut,
            timedOut = timedOut,
            processTreeExited = treeExited
        )
    }
}
