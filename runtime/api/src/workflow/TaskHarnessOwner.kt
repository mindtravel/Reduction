package com.mindtravel.reduction.runtime.api.workflow

import java.util.UUID

/** Owns the selected task backend, including one whose shutdown has yet to be confirmed. */
class TaskHarnessOwner<K : Any, H : AutoCloseable>(
    private val refresh: (H) -> Unit,
    private val create: (K) -> H,
) : AutoCloseable {
    private data class Entry<K, H>(val kind: K, val harness: H, val activation: String = UUID.randomUUID().toString())

    private val transition = Any()
    @Volatile private var ready: Entry<K, H>? = null
    private var owned: Entry<K, H>? = null
    private var closed = false
    @Volatile private var attempted = false
    @Volatile private var failure: Throwable? = null

    fun currentOrNull(): H? = ready?.harness

    fun current(): H = currentOrNull() ?: throw (failure ?: IllegalStateException("任务 Harness 正在切换或尚未就绪"))
    fun activeKind(): K? = ready?.kind
    fun activation(): String = ready?.activation ?: throw (failure ?: IllegalStateException("任务 Harness 尚未就绪"))

    fun isCurrent(harness: H): Boolean = ready?.harness === harness

    fun start(configured: () -> K): H {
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

    fun select(kind: K, restart: Boolean = false, persist: () -> Unit = {}): H = synchronized(transition) {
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
                refresh(next.harness)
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
