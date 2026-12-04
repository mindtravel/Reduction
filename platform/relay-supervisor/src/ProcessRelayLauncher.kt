package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Starts the real listener and tunnel processes with [ProcessBuilder]. */
class ProcessRelayLauncher private constructor(
    private val listenerCommand: () -> List<String>,
    private val tunnelCommand: (String?) -> List<String>,
    private val transportErrorFile: Path?,
) : RelayLauncher {
    constructor(
        commands: RelayCommandBuilder,
        runtimePath: String,
        transportErrorFile: Path? = null,
    ) : this(
        { commands.listenerCommand(runtimePath) },
        { source -> commands.tunnelCommand(source ?: throw IllegalStateException("Relay network interface has no IPv4 source address.")) },
        transportErrorFile,
    )

    /** Static-command form used by process-level tests that do not need the real builder. */
    constructor(
        listenerCommand: List<String>,
        tunnelCommand: List<String>,
        transportErrorFile: Path? = null,
    ) : this(
        { listenerCommand },
        { _ -> tunnelCommand },
        transportErrorFile,
    )

    override fun start(child: Child, sourceAddress: String?): ChildHandle {
        val command = when (child) {
            Child.Listener -> listenerCommand()
            Child.Tunnel -> tunnelCommand(sourceAddress)
        }
        val builder = ProcessBuilder(command)
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        if (child == Child.Tunnel && transportErrorFile != null) {
            transportErrorFile.parent?.let { java.nio.file.Files.createDirectories(it) }
            builder.redirectError(ProcessBuilder.Redirect.appendTo(transportErrorFile.toFile()))
        } else {
            builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        }
        return ProcessChildHandle(builder.start())
    }

    private class ProcessChildHandle(private val process: Process) : ChildHandle {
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
    }
}
