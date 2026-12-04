package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Starts the real listener and tunnel processes with [ProcessBuilder]. */
class ProcessRelayLauncher(
    private val listenerCommand: List<String>,
    private val tunnelCommand: List<String>,
    private val transportErrorFile: Path? = null,
) : RelayLauncher {
    override fun start(child: Child): ChildHandle {
        val command = when (child) {
            Child.Listener -> listenerCommand
            Child.Tunnel -> tunnelCommand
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
    }
}
