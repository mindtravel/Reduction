package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Starts the real SSH tunnel process with [ProcessBuilder]. */
class ProcessRelayLauncher private constructor(
    private val tunnelCommand: (String?) -> List<String>,
    private val tunnelErrorLog: ChildErrorLog?,
) : RelayLauncher {
    constructor(commands: RelayCommandBuilder, transportErrorFile: Path? = null) : this(
        { source ->
            commands.tunnelCommand(source ?: throw IllegalStateException("Relay network interface has no IPv4 source address."))
        },
        transportErrorFile?.let { ChildErrorLog(it) },
    )

    /** Static-command form used by process-level tests that do not need the real builder. */
    constructor(tunnelCommand: List<String>, transportErrorFile: Path? = null) : this(
        { _ -> tunnelCommand },
        transportErrorFile?.let { ChildErrorLog(it) },
    )

    override fun start(child: Child, sourceAddress: String?): ChildHandle {
        require(child == Child.Tunnel)
        val builder = ProcessBuilder(tunnelCommand(sourceAddress))
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val startOffset = if (tunnelErrorLog != null) {
            tunnelErrorLog.prepare()
            builder.redirectError(ProcessBuilder.Redirect.appendTo(tunnelErrorLog.file.toFile()))
            tunnelErrorLog.size()
        } else {
            builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            0L
        }
        return ProcessChildHandle(builder.start(), tunnelErrorLog, startOffset)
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
