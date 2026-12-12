package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The cross-process stop request. `owner.ps1` uses a named event; the JVM supervisor reads
 * a marker file in `public-sync/` instead so no Windows-only event API is needed.
 */
interface StopSignal {
    fun isRequested(): Boolean
    fun request()
    fun clear()
}

object NoStopSignal : StopSignal {
    override fun isRequested(): Boolean = false
    override fun request() = Unit
    override fun clear() = Unit
}

class FileStopSignal(installDir: Path) : StopSignal {
    private val file = installDir.toAbsolutePath().normalize()
        .resolve("public-sync")
        .resolve(STOP_FILE_NAME)

    override fun isRequested(): Boolean = Files.exists(file)

    override fun request() {
        Files.createDirectories(file.parent)
        Files.writeString(file, "stop", StandardCharsets.UTF_8)
    }

    override fun clear() {
        Files.deleteIfExists(file)
    }

    companion object {
        const val STOP_FILE_NAME = "supervisor.stop"
    }
}

/** Shared exclusive lock that proves no supervisor still owns the installation directory. */
internal class SupervisorLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
) : AutoCloseable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        fun tryAcquire(installDir: Path): SupervisorLock? {
            val directory = installDir.toAbsolutePath().normalize().resolve("public-sync")
            Files.createDirectories(directory)
            val channel = FileChannel.open(
                directory.resolve(LOCK_FILE_NAME),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
            val lock: FileLock? = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                channel.close()
                return null
            }
            return SupervisorLock(channel, lock)
        }

        const val LOCK_FILE_NAME = "supervisor.lock"
    }
}

/**
 * Take the supervisor lock, tolerating a `--operation Status` probe that momentarily owns
 * it. A genuinely running supervisor still yields null, just after the bounded wait.
 */
internal fun acquireSupervisorLock(
    installDir: Path,
    waitMillis: Long = STATUS_PROBE_WAIT_MILLIS,
): SupervisorLock? {
    val deadline = System.nanoTime() + waitMillis * 1_000_000
    while (true) {
        val lock = SupervisorLock.tryAcquire(installDir)
        if (lock != null) return lock
        if (System.nanoTime() >= deadline) return null
        try {
            Thread.sleep(STATUS_PROBE_STEP_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
    }
}

private const val STATUS_PROBE_WAIT_MILLIS = 250L
private const val STATUS_PROBE_STEP_MILLIS = 20L

/**
 * Port of `Stop-RelayWorker`: signal first, then wait until the supervisor releases the
 * lock. A timeout means the supervisor exit is unconfirmed, never that it stopped.
 */
fun stopRunningSupervisor(
    installDir: Path,
    settings: RelaySettings,
    clock: RelayClock,
) {
    val signal = FileStopSignal(installDir)
    signal.request()
    val deadline = clock.nowMillis() + settings.stopTimeoutMillis
    while (true) {
        val lock = SupervisorLock.tryAcquire(installDir)
        if (lock != null) {
            try {
                signal.clear()
            } finally {
                lock.close()
            }
            return
        }
        val remaining = deadline - clock.nowMillis()
        if (remaining <= 0) {
            throw IllegalStateException("Relay supervisor exit is unconfirmed")
        }
        clock.sleep(minOf(settings.signalPollMillis, remaining))
    }
}
