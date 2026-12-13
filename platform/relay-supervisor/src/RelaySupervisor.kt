package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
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

    /** Snapshot taken before termination so draining can follow children that outlive them. */
    fun descendants(): List<ProcessHandle> = emptyList()

    /** Exit code once the process has exited, or null when the platform does not report it. */
    fun exitCode(): Int? = null

    /** Last non-empty stderr line the child wrote, or null when its launcher keeps no log. */
    fun lastErrorLine(): String? = null

    /** Trim the child's stderr log once it is safe to touch (the process has exited). */
    fun boundErrorLog() {}
}

/** Confirms that the listener the supervisor launched owns the loopback port. */
fun interface ListenerProbe {
    fun isListening(port: Int, ownerPid: Long): Boolean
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
 * Real listener readiness probe: a loopback TCP connect plus a check that the launched
 * process is still alive. The JVM cannot reliably prove that the listening socket belongs
 * to that exact pid; exact owner-pid verification is delegated to the Windows-integration
 * task, which can query `Get-NetTCPConnection ... OwningProcess`.
 */
class SocketListenerProbe(
    private val connectTimeoutMillis: Int = 250,
) : ListenerProbe {
    override fun isListening(port: Int, ownerPid: Long): Boolean {
        val alive = ProcessHandle.of(ownerPid).map { it.isAlive }.orElse(false)
        if (!alive) return false
        return try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(LoopbackHosts.ipv4, port),
                    connectTimeoutMillis,
                )
                true
            }
        } catch (_: IOException) {
            false
        }
    }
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
    private val localPort: Int = 0,
    private val listenerProbe: ListenerProbe = ListenerProbe { _, _ -> true },
    private val sourceAddressLookup: SourceAddressLookup = SourceAddressLookup { LoopbackHosts.ipv4 },
    private val stopSignal: StopSignal = NoStopSignal,
    private val childRecords: ChildRecordStore? = null,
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
            // A forcibly killed predecessor cannot run its shutdown hook. Its recorded
            // children are terminated here before this supervisor launches replacements.
            childRecords?.terminateStale()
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

    /** Terminate every child first, then confirm exit and drain the listener's descendants. */
    private fun stopAll(): SupervisorOutcome {
        // Capture before termination: the listener's outbound curl requests may outlive it.
        val listenerDescendants = children[Child.Listener]?.handle?.descendants().orEmpty()

        val deadline = clock.nowMillis() + settings.stopTimeoutMillis
        // Both processes share the deadline. Neither should wait for the other
        // to finish before it receives its own stop request.
        val stopping = children.filterValues { it.handle.isAlive }
        stopping.values.forEach { it.handle.terminate() }
        var confirmed = true
        for ((child, record) in children) {
            if (child in stopping) {
                val remaining = (deadline - clock.nowMillis()).coerceAtLeast(0)
                if (!record.handle.awaitExit(remaining) || record.handle.isAlive) confirmed = false
            }
            if (!record.handle.isAlive) childRecords?.forget(child)
        }
        children.clear()

        if (!drain(listenerDescendants)) confirmed = false
        // When a stop cannot be confirmed the records stay behind so the next supervisor
        // can finish the job after the scheduled task restarts it.
        if (confirmed) childRecords?.clear()
        return if (confirmed) SupervisorOutcome.STOPPED else SupervisorOutcome.STOP_UNCONFIRMED
    }

    private fun drain(descendants: List<ProcessHandle>): Boolean {
        if (descendants.isEmpty()) return true
        val deadline = clock.nowMillis() + settings.drainTimeoutMillis
        while (true) {
            if (descendants.none { it.isAlive }) return true
            val remaining = deadline - clock.nowMillis()
            if (remaining <= 0) return false
            clock.sleep(minOf(settings.signalPollMillis, remaining))
        }
    }

    private fun observe(): Observed {
        val now = clock.nowMillis()
        fun observation(child: Child): ChildObservation {
            val record = children[child] ?: return ChildObservation.Absent
            if (record.handle.isAlive) {
                val since = record.handle.startInstant.toEpochMilli()
                return if (child == Child.Listener &&
                    listenerProbe.isListening(localPort, record.handle.pid)
                ) {
                    ChildObservation.Ready(since)
                } else {
                    ChildObservation.Running(since)
                }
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
        return Observed(
            listener = observation(Child.Listener),
            tunnel = tunnel,
            sourceAddress = sourceAddressLookup.sourceAddress(),
        )
    }

    /**
     * Persist what a reader should see. Writes only when the snapshot changes, so a 250 ms
     * reader never depends on catching a short-lived child alive: the launch count and the
     * last exit remain after the process is gone.
     */
    private fun publishStatus(intent: RelayIntent, observed: Observed) {
        val store = statusStore ?: return
        val status = RelayStatus(
            desired = intent.desired,
            paused = intent.pause.isNotEmpty(),
            supervisor = supervisorStatus,
            listener = childStatus(Child.Listener, observed.listener),
            tunnel = childStatus(Child.Tunnel, observed.tunnel),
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

    private fun childStatus(child: Child, observation: ChildObservation): ChildStatus {
        val record = children[child]
            ?: return ChildStatus(
                state = ChildStatus.STATE_ABSENT,
                starts = childStarts[child] ?: 0,
                lastExit = lastExits[child],
            )
        val state = when (observation) {
            ChildObservation.Absent -> ChildStatus.STATE_ABSENT
            is ChildObservation.Running -> ChildStatus.STATE_RUNNING
            is ChildObservation.Ready -> ChildStatus.STATE_READY
            is ChildObservation.Exited -> ChildStatus.STATE_EXITED
        }
        return ChildStatus(
            state = state,
            pid = record.handle.pid,
            startedAt = record.handle.startInstant,
            starts = childStarts[child] ?: 0,
            lastExit = lastExits[child],
        )
    }

    private fun perform(actions: List<Action>, observed: Observed) {
        var waitUntil: Long? = null
        for (action in actions) {
            when (action) {
                Action.StartListener -> startChild(Child.Listener, null)
                Action.StartTunnel -> startChild(Child.Tunnel, observed.sourceAddress)
                is Action.Stop -> stopChild(action.child)
                is Action.WaitUntil -> waitUntil = maxOf(waitUntil ?: action.millis, action.millis)
            }
        }
        waitUntil?.let { until ->
            waitWithoutMissingStop(until)
        }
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
        childRecords?.record(child, handle.pid, handle.startInstant)
    }

    private fun stopChild(child: Child): Boolean {
        val record = children.remove(child) ?: return true
        if (!record.handle.isAlive) {
            childRecords?.forget(child)
            return true
        }
        record.handle.terminate()
        val exited = record.handle.awaitExit(settings.stopTimeoutMillis)
        if (exited) childRecords?.forget(child)
        return exited
    }

    companion object {
        /**
         * A supervisor that exits through the JVM must not leave its children behind, so
         * forcibly end every descendant from the shutdown hook on every platform. A
         * forcibly killed supervisor cannot run this hook; the scheduled task restarts it
         * and the next start terminates the children recorded in `public-sync/children.json`.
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
