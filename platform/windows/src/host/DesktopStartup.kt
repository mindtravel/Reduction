package com.mindtravel.reduction.desktop

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object DesktopStartupTiming {
    private val origin = System.nanoTime()
    fun <T> measure(phase: String, work: () -> T): T {
        val start = System.nanoTime()
        try { return work() } finally {
            if (System.getenv("REDUCTION_STARTUP_METRICS") == "1")
                System.err.println("DesktopStartup $phase startNs=${start-origin} elapsedNs=${System.nanoTime()-start}")
        }
    }
}

internal class WorkspaceStartup(private val recover: () -> Unit, private val fallbackMillis: Long = 30_000,
                                private val failed: (Exception) -> Unit) : AutoCloseable {
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it,"desktop-workspace-startup").apply { isDaemon=true } }
    private var started = false
    private var closed = false
    @Synchronized fun serverReady() {
        if (!closed && !started) worker.schedule(::pageReady,fallbackMillis,TimeUnit.MILLISECONDS)
    }
    @Synchronized fun pageReady() {
        if (closed || started) return
        started = true
        worker.execute {
            try { recover() } catch (e: Exception) {
                failed(e)
                synchronized(this) { started = false; serverReady() }
            }
        }
    }
    @Synchronized override fun close() { closed = true; worker.shutdownNow() }
}
