package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant

interface IntentSource {
    val installationDirectory: Path

    /** Re-read on every tick so an owner operation takes effect without a restart signal. */
    fun read(): RelayIntent
}

class FileIntentSource(
    directory: Path,
    private val identity: String = "",
) : IntentSource {
    override val installationDirectory: Path = directory.toAbsolutePath().normalize()
    val ownerFile: Path = installationDirectory.resolve("public-sync").resolve("owner.json")

    override fun read(): RelayIntent {
        if (!Files.exists(ownerFile)) {
            return RelayIntent(
                desired = RelayIntent.Desired.Stopped,
                runtime = installationDirectory.resolve("installation.json").toString(),
                identity = identity,
            )
        }
        return RelayIntent.parse(ownerFile)
    }

    /** Same write shape as `Write-RelayOwner`: temp file then atomic replace. */
    fun write(intent: RelayIntent) {
        val parent = ownerFile.parent
        Files.createDirectories(parent)
        val temp = parent.resolve("${ownerFile.fileName}.${System.nanoTime()}.tmp")
        try {
            Files.writeString(temp, intent.toJson(), StandardCharsets.UTF_8)
            try {
                Files.move(temp, ownerFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, ownerFile, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

interface RelayLauncher {
    fun start(child: Child): ChildHandle
}

interface ChildHandle {
    val isAlive: Boolean
    val pid: Long
    val startInstant: Instant
    fun terminate()
    fun awaitExit(timeoutMillis: Long): Boolean
}

interface RelayClock {
    fun nowMillis(): Long
    fun sleep(millis: Long)
}

object SystemRelayClock : RelayClock {
    override fun nowMillis(): Long = Instant.now().toEpochMilli()

    override fun sleep(millis: Long) {
        if (millis <= 0) return
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

typealias Clock = RelayClock
typealias Launcher = RelayLauncher

enum class SupervisorOutcome {
    ALREADY_RUNNING,
    STOPPED,
    STOP_UNCONFIRMED,
}

/**
 * Observes the two children it started itself, asks [decide] what to do and performs it.
 * Children are identified by the handles and pid/start instants returned by [launcher];
 * the supervisor never enumerates the system process table.
 */
class RelaySupervisor(
    private val intentSource: IntentSource,
    private val launcher: RelayLauncher,
    private val clock: RelayClock,
    private val settings: RelaySettings,
) {
    private data class ChildRecord(
        val handle: ChildHandle,
        var exitedAtMillis: Long? = null,
    )

    private val children = linkedMapOf<Child, ChildRecord>()

    @Volatile
    private var stopRequested = false

    fun requestStop() {
        stopRequested = true
    }

    fun run(): SupervisorOutcome {
        val lock = tryAcquireLock() ?: return SupervisorOutcome.ALREADY_RUNNING
        try {
            while (true) {
                if (stopRequested) return stopAll()

                val intent = intentSource.read()
                val observed = observe()
                val actions = decide(intent, observed, clock.nowMillis(), settings)
                if (!intent.isRunning) return stopAll()

                perform(actions)
                if (stopRequested) return stopAll()
            }
        } finally {
            lock.close()
        }
    }

    /** Terminate every child first, then confirm exit within one shared stop timeout. */
    private fun stopAll(): SupervisorOutcome {
        val toStop = children.values.filter { it.handle.isAlive }
        for (record in toStop) record.handle.terminate()
        val deadline = clock.nowMillis() + settings.stopTimeoutMillis
        var confirmed = true
        for (record in toStop) {
            val remaining = (deadline - clock.nowMillis()).coerceAtLeast(0)
            if (!record.handle.awaitExit(remaining)) confirmed = false
        }
        children.clear()
        return if (confirmed) SupervisorOutcome.STOPPED else SupervisorOutcome.STOP_UNCONFIRMED
    }

    private fun observe(): Observed {
        val now = clock.nowMillis()
        fun observation(child: Child): ChildObservation {
            val record = children[child] ?: return ChildObservation.Absent
            if (record.handle.isAlive) {
                return ChildObservation.Running(record.handle.startInstant.toEpochMilli())
            }
            val exitedAt = record.exitedAtMillis ?: now.also { record.exitedAtMillis = it }
            return ChildObservation.Exited(exitedAt)
        }
        return Observed(observation(Child.Listener), observation(Child.Tunnel))
    }

    private fun perform(actions: List<Action>) {
        var waitUntil: Long? = null
        for (action in actions) {
            when (action) {
                Action.StartListener -> startChild(Child.Listener)
                Action.StartTunnel -> startChild(Child.Tunnel)
                is Action.Stop -> stopChild(action.child)
                is Action.WaitUntil -> waitUntil = maxOf(waitUntil ?: action.millis, action.millis)
            }
        }
        waitUntil?.let { until ->
            clock.sleep((until - clock.nowMillis()).coerceAtLeast(0))
        }
    }

    private fun startChild(child: Child) {
        children[child] = ChildRecord(launcher.start(child))
    }

    private fun stopChild(child: Child): Boolean {
        val record = children.remove(child) ?: return true
        if (!record.handle.isAlive) return true
        record.handle.terminate()
        return record.handle.awaitExit(settings.stopTimeoutMillis)
    }

    private fun tryAcquireLock(): FileLockHandle? {
        val directory = intentSource.installationDirectory.resolve("public-sync")
        Files.createDirectories(directory)
        val channel = FileChannel.open(
            directory.resolve("supervisor.lock"),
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
        return FileLockHandle(channel, lock)
    }

    private class FileLockHandle(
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
    }

    companion object {
        /**
         * A crashed supervisor must not leave its children behind. The Windows-integration
         * task will additionally bind the process tree to a Windows job object; until then,
         * forcibly end every descendant from the shutdown hook on every platform.
         */
        fun installShutdownHook() {
            Runtime.getRuntime().addShutdownHook(
                Thread(
                    {
                        ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
                    },
                    "relay-supervisor-shutdown",
                ),
            )
        }
    }
}
