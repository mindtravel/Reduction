package com.mindtravel.reduction.desktop

import java.util.UUID

internal enum class TaskHarnessKind(val wire: String) {
    SUPER_AGENT("superagent"), LEGACY("legacy");

    companion object {
        fun parse(value: String) = entries.singleOrNull { it.wire == value }
            ?: throw IllegalArgumentException("未知任务 Harness")
    }
}

/** Owns the selected task backend, including one whose shutdown has yet to be confirmed. */
internal class TaskHarnessOwner(private val create: (TaskHarnessKind) -> TaskHarness) : AutoCloseable {
    private data class Entry(val kind: TaskHarnessKind, val harness: TaskHarness, val activation: String = UUID.randomUUID().toString())

    private val transition = Any()
    @Volatile private var ready: Entry? = null
    private var owned: Entry? = null
    private var closed = false
    @Volatile private var attempted = false
    @Volatile private var failure: Throwable? = null

    fun currentOrNull(): TaskHarness? = ready?.harness

    fun current(): TaskHarness = currentOrNull() ?: throw (failure ?: IllegalStateException("任务 Harness 正在切换或尚未就绪"))
    fun activeKind(): TaskHarnessKind? = ready?.kind
    fun activation(): String = ready?.activation ?: throw (failure ?: IllegalStateException("任务 Harness 尚未就绪"))

    fun isCurrent(harness: TaskHarness): Boolean = ready?.harness === harness

    fun start(configured: () -> TaskHarnessKind): TaskHarness {
        if (attempted) return current()
        return synchronized(transition) {
            if (attempted) return@synchronized current()
            attempted = true
            try { select(configured()) } catch (error: Throwable) {
                failure = error
                throw error
            }
        }
    }

    fun select(kind: TaskHarnessKind, restart: Boolean = false, persist: () -> Unit = {}): TaskHarness = synchronized(transition) {
        check(!closed) { "任务 Harness 已关闭" }
        if (!restart) ready?.takeIf { it.kind == kind }?.let { return@synchronized it.harness }
        attempted = true
        failure = null
        try {
            retire()
            persist()
            val next = Entry(kind, create(kind))
            owned = next
            try {
                DesktopStartupTiming.measure("refresh") { next.harness.refresh() }
            } catch (error: Throwable) {
                try { retire() } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
                throw error
            }
            ready = next
            next.harness
        } catch (error: Throwable) {
            failure = error
            throw error
        }
    }

    private fun retire() {
        ready = null
        owned?.harness?.close()
        owned = null
    }

    override fun close() = synchronized(transition) {
        closed = true
        retire()
    }
}
