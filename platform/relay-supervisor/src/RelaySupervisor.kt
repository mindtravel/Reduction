package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
    fun start(child: Child, sourceAddress: String? = null): ChildHandle
}

interface ChildHandle {
    val isAlive: Boolean
    val pid: Long
    val startInstant: Instant
    fun terminate()
    fun awaitExit(timeoutMillis: Long): Boolean

    /** Snapshot taken before termination so shutdown can follow the tunnel's helpers. */
    fun descendants(): List<ProcessHandle> = emptyList()

    /** Exit code once the process has exited, or null when the platform does not report it. */
    fun exitCode(): Int? = null

    /** Last non-empty stderr line the child wrote, or null when its launcher keeps no log. */
    fun lastErrorLine(): String? = null

    /** Trim the child's stderr log once it is safe to touch (the process has exited). */
    fun boundErrorLog() {}
}

/** Resolved again on every tick, like `Get-NetIPAddress ... AddressState -eq Preferred`. */
fun interface SourceAddressLookup {
    fun sourceAddress(): String?

    /** Drops a cached answer so the next read queries the platform again. */
    fun invalidate() {}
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
 * Keeps one SSH tunnel alive: observes the child it started itself, asks [decide] what to do
 * and performs it. Children are identified by the handles returned by [launcher]; the
 * supervisor never enumerates the system process table.
 */
class RelaySupervisor(
    private val intentSource: IntentSource,
    private val launcher: RelayLauncher,
    private val clock: RelayClock,
    private val settings: RelaySettings,
    private val sourceAddressLookup: SourceAddressLookup = SourceAddressLookup { LoopbackHosts.ipv4 },
    private val stopSignal: StopSignal = NoStopSignal,
    private val statusStore: RelayStatusStore? = null,
) {
    private data class ChildRecord(
        val handle: ChildHandle,
        var exitedAtMillis: Long? = null,
    )

    private val children = linkedMapOf<Child, ChildRecord>()
    private val childStarts = linkedMapOf<Child, Int>()
    private val lastExits = linkedMapOf<Child, ChildExit>()
    private val supervisorStatus = SupervisorStatus(
        pid = ProcessHandle.current().pid(),
        startedAt = Instant.now(),
    )

    @Volatile
    private var lastPublished: RelayStatus? = null

    @Volatile
    private var stopRequested = false

    fun requestStop() {
        stopRequested = true
    }

    fun run(): SupervisorOutcome {
        val lock = acquireSupervisorLock(intentSource.installationDirectory)
            ?: return SupervisorOutcome.ALREADY_RUNNING
        try {
            stopSignal.clear()
            while (true) {
                if (shouldStop()) return stopAll()

                val intent = intentSource.read()
                val observed = observe()
                publishStatus(intent, observed)
                val actions = decide(intent, observed, clock.nowMillis(), settings)
                if (!intent.isRunning) return stopAll()

                perform(actions, observed)
            }
        } finally {
            lock.close()
        }
    }

    private fun shouldStop(): Boolean = stopRequested || stopSignal.isRequested()

    /** Terminate the tunnel and confirm its exit before reporting stopped. */
    private fun stopAll(): SupervisorOutcome {
        val deadline = clock.nowMillis() + settings.stopTimeoutMillis
        var confirmed = true
        for (record in children.values) {
            if (record.handle.isAlive) {
                record.handle.terminate()
                val remaining = (deadline - clock.nowMillis()).coerceAtLeast(0)
                if (!record.handle.awaitExit(remaining)) confirmed = false
            }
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
            val exitedAt = record.exitedAtMillis ?: now.also {
                record.exitedAtMillis = it
                lastExits[child] = ChildExit(
                    at = Instant.ofEpochMilli(it),
                    code = record.handle.exitCode(),
                    error = sanitizedExitError(record.handle.lastErrorLine()),
                )
                // The process is gone, so its append handle cannot race this trim.
                record.handle.boundErrorLog()
            }
            return ChildObservation.Exited(exitedAt)
        }
        val tunnelWasExited = children[Child.Tunnel]?.exitedAtMillis != null
        val tunnel = observation(Child.Tunnel)
        // The address may have changed while the tunnel was down; refresh before deciding.
        if (tunnel is ChildObservation.Exited && !tunnelWasExited) {
            sourceAddressLookup.invalidate()
        }
        return Observed(tunnel = tunnel, sourceAddress = sourceAddressLookup.sourceAddress())
    }

    /** Persist what a reader should see. Writes only when the snapshot changes. */
    private fun publishStatus(intent: RelayIntent, observed: Observed) {
        val store = statusStore ?: return
        val status = RelayStatus(
            desired = intent.desired,
            supervisor = supervisorStatus,
            tunnel = childStatus(observed.tunnel),
            sourceAddress = observed.sourceAddress,
        )
        if (status == lastPublished) return
        try {
            store.write(status)
            lastPublished = status
        } catch (_: Exception) {
            // Status is a report; losing it must not stop supervision.
        }
    }

    private fun childStatus(observation: ChildObservation): ChildStatus {
        val record = children[Child.Tunnel]
            ?: return ChildStatus(
                state = ChildStatus.STATE_ABSENT,
                starts = childStarts[Child.Tunnel] ?: 0,
                lastExit = lastExits[Child.Tunnel],
            )
        val state = when (observation) {
            ChildObservation.Absent -> ChildStatus.STATE_ABSENT
            is ChildObservation.Running -> ChildStatus.STATE_RUNNING
            is ChildObservation.Exited -> ChildStatus.STATE_EXITED
        }
        return ChildStatus(
            state = state,
            pid = record.handle.pid,
            startedAt = record.handle.startInstant,
            starts = childStarts[Child.Tunnel] ?: 0,
            lastExit = lastExits[Child.Tunnel],
        )
    }

    private fun perform(actions: List<Action>, observed: Observed) {
        var waitUntil: Long? = null
        for (action in actions) {
            when (action) {
                Action.StartTunnel -> startChild(Child.Tunnel, observed.sourceAddress)
                is Action.Stop -> stopChild(action.child)
                is Action.WaitUntil -> waitUntil = maxOf(waitUntil ?: action.millis, action.millis)
            }
        }
        waitUntil?.let { until -> waitWithoutMissingStop(until) }
    }

    /** Wait in bounded slices so a file stop signal does not have to wait for the next poll. */
    private fun waitWithoutMissingStop(untilMillis: Long) {
        while (!shouldStop()) {
            val remaining = untilMillis - clock.nowMillis()
            if (remaining <= 0) return
            clock.sleep(minOf(settings.signalPollMillis, remaining))
        }
    }

    private fun startChild(child: Child, sourceAddress: String?) {
        val handle = launcher.start(child, sourceAddress)
        children[child] = ChildRecord(handle)
        childStarts[child] = (childStarts[child] ?: 0) + 1
    }

    private fun stopChild(child: Child): Boolean {
        val record = children.remove(child) ?: return true
        if (!record.handle.isAlive) return true
        record.handle.terminate()
        return record.handle.awaitExit(settings.stopTimeoutMillis)
    }

    companion object {
        /**
         * A supervisor that exits through the JVM must not leave its child behind, so
         * forcibly end every descendant from the shutdown hook.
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
