package com.mindtravel.reduction.desktop

internal enum class TaskHarnessKind { SUPER_AGENT, LEGACY }

/** Owns the selected task backend, including one whose shutdown has yet to be confirmed. */
internal class TaskHarnessOwner(private val create: (TaskHarnessKind) -> TaskHarness) : AutoCloseable {
    private data class Entry(val kind: TaskHarnessKind, val harness: TaskHarness)

    private val transition = Any()
    @Volatile private var ready: Entry? = null
    private var owned: Entry? = null
    private var closed = false

    fun currentOrNull(): TaskHarness? = ready?.harness

    fun current(): TaskHarness = checkNotNull(currentOrNull()) { "任务 Harness 正在切换或尚未就绪" }

    fun isCurrent(harness: TaskHarness): Boolean = ready?.harness === harness

    fun select(kind: TaskHarnessKind): TaskHarness = synchronized(transition) {
        check(!closed) { "任务 Harness 已关闭" }
        ready?.takeIf { it.kind == kind }?.let { return@synchronized it.harness }
        retire()
        val next = Entry(kind, create(kind))
        owned = next
        try {
            DesktopStartupTiming.measure("refresh") { next.harness.refresh() }
        } catch (failure: Exception) {
            try {
                retire()
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        ready = next
        next.harness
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
