package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Starts the real listener and tunnel processes with [ProcessBuilder]. */
class ProcessRelayLauncher private constructor(
    private val listenerCommand: () -> List<String>,
    private val tunnelCommand: (String?) -> List<String>,
    private val listenerErrorLog: ChildErrorLog?,
    private val tunnelErrorLog: ChildErrorLog?,
) : RelayLauncher {
    constructor(
        commands: RelayCommandBuilder,
        runtimePath: String,
        listenerErrorFile: Path? = null,
        transportErrorFile: Path? = null,
    ) : this(
        { commands.listenerCommand(runtimePath) },
        { source -> commands.tunnelCommand(source ?: throw IllegalStateException("Relay network interface has no IPv4 source address.")) },
        listenerErrorFile?.let { ChildErrorLog(it) },
        transportErrorFile?.let { ChildErrorLog(it) },
    )

    /** Static-command form used by process-level tests that do not need the real builder. */
    constructor(
        listenerCommand: List<String>,
        tunnelCommand: List<String>,
        transportErrorFile: Path? = null,
    ) : this(
        { listenerCommand },
        { _ -> tunnelCommand },
        null,
        transportErrorFile?.let { ChildErrorLog(it) },
    )

    /** Static-command form that also keeps the listener's stderr for status evidence. */
    constructor(
        listenerCommand: List<String>,
        tunnelCommand: List<String>,
        listenerErrorFile: Path?,
        transportErrorFile: Path?,
    ) : this(
        { listenerCommand },
        { _ -> tunnelCommand },
        listenerErrorFile?.let { ChildErrorLog(it) },
        transportErrorFile?.let { ChildErrorLog(it) },
    )

    override fun start(child: Child, sourceAddress: String?): ChildHandle {
        val command = when (child) {
            Child.Listener -> listenerCommand()
            Child.Tunnel -> tunnelCommand(sourceAddress)
        }
        val errorLog = when (child) {
            Child.Listener -> listenerErrorLog
            Child.Tunnel -> tunnelErrorLog
        }
        val builder = ProcessBuilder(command)
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val startOffset = if (errorLog != null) {
            errorLog.prepare()
            builder.redirectError(ProcessBuilder.Redirect.appendTo(errorLog.file.toFile()))
            errorLog.size()
        } else {
            builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            0L
        }
        return ProcessChildHandle(builder.start(), errorLog, startOffset)
    }

    private class ProcessChildHandle(
        private val process: Process,
        private val errorLog: ChildErrorLog?,
        private val errorLogStart: Long,
    ) : ChildHandle {
        override val isAlive: Boolean get() = process.isAlive
        override val pid: Long get() = process.pid()
        override val startInstant: Instant =
            process.toHandle().info().startInstant().orElse(Instant.EPOCH)

        override fun terminate() {
            process.destroy()
        }

        override fun awaitExit(timeoutMillis: Long): Boolean = try {
            process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        override fun descendants(): List<ProcessHandle> =
            process.toHandle().descendants().toList()

        override fun exitCode(): Int? = try {
            if (process.isAlive) null else process.exitValue()
        } catch (_: Exception) {
            null
        }

        override fun lastErrorLine(): String? = errorLog?.lastNonEmptyLine(errorLogStart)

        override fun boundErrorLog() {
            errorLog?.bound()
        }
    }
}
