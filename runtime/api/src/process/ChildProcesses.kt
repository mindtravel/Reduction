package com.mindtravel.reduction.runtime.process

import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The child processes this desktop process started and still owns. Entries are keyed by the
 * exact process handle returned by [ProcessBuilder.start]; nothing is ever found by image name.
 * Shutdown stops the children through their owners first, then this registry ends any that remain.
 */
object ChildProcesses {
    private data class Entry(val pid: Long, val started: Instant?, val handle: ProcessHandle)

    private val lock = Any()
    private val entries = LinkedHashMap<Long, Entry>()

    fun register(process: Process): Process {
        // A process without a handle cannot be ended by handle later; its owner still stops it.
        val handle = runCatching { process.toHandle() }.getOrNull() ?: return process
        val started = runCatching { handle.info().startInstant().orElse(null) }.getOrNull()
        synchronized(lock) { entries[handle.pid()] = Entry(handle.pid(), started, handle) }
        return process
    }

    fun unregister(process: Process) {
        val handle = runCatching { process.toHandle() }.getOrNull() ?: return
        synchronized(lock) {
            val entry = entries[handle.pid()] ?: return
            if (entry.handle == handle) entries.remove(handle.pid())
        }
    }

    /** PIDs currently registered and still alive; used by tests and shutdown evidence. */
    fun alivePids(): List<Long> = synchronized(lock) {
        entries.values.filter { runCatching { it.handle.isAlive }.getOrDefault(false) }.map { it.pid }.sorted()
    }

    /**
     * Ends every still-live process this process started, together with its descendants, and
     * waits up to [timeoutMillis] for them to exit. Returns the PIDs still alive afterwards.
     */
    fun terminateAll(timeoutMillis: Long = 5_000L): List<Long> {
        val snapshot = synchronized(lock) {
            entries.values.filter { runCatching { it.handle.isAlive }.getOrDefault(false) }
        }
        val descendants = snapshot.flatMap { entry ->
            runCatching { entry.handle.descendants().toList() }.getOrDefault(emptyList())
        }
        // End descendants first, then the registered child itself.
        (descendants + snapshot.map { it.handle }).distinct().reversed().forEach { handle ->
            runCatching { if (handle.isAlive) handle.destroy() }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(1))
        val handles = (snapshot.map { it.handle } + descendants).distinct()
        for (handle in handles) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            runCatching { handle.onExit().get(remaining, TimeUnit.NANOSECONDS) }
        }
        // Anything that ignored the polite request is ended by handle, never by name.
        handles.filter { runCatching { it.isAlive }.getOrDefault(false) }.forEach { handle ->
            runCatching { handle.destroyForcibly() }
        }
        for (handle in handles) {
            val remaining = (deadline - System.nanoTime()).coerceAtLeast(TimeUnit.MILLISECONDS.toNanos(200))
            runCatching { handle.onExit().get(remaining, TimeUnit.NANOSECONDS) }
        }
        val remaining = synchronized(lock) {
            entries.values.filter { runCatching { it.handle.isAlive }.getOrDefault(false) }.map { it.pid }.sorted()
        }
        synchronized(lock) {
            entries.entries.removeIf { entry ->
                !runCatching { entry.value.handle.isAlive }.getOrDefault(false)
            }
        }
        return remaining
    }
}
