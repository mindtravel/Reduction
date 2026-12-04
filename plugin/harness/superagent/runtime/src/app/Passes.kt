/* Kotlin port of pinned SuperAgent app/passes.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthEntry
import java.time.Instant
import java.util.concurrent.*

/** Serial periodic/on-demand passes; callers share one follow-up while a pass is running. */
class Passes(
    private val receiveTrigger: (Trigger) -> String,
    private val evaluateDue: () -> Unit,
    private val effects: Effects,
    private val health: HealthEntry,
    private val control: ScheduledExecutorService,
    private val configured: () -> Boolean,
    private val closing: () -> Boolean,
    private val aborted: () -> Boolean = { false },
    private val now: () -> String = { instantTime(Instant.now()) }
) {
    private val monitor = Any()
    private var timer: ScheduledFuture<*>? = null
    private var stopped = false
    private var pumping: CompletableFuture<Unit>? = null
    private var pumpAgain: CompletableFuture<Unit>? = null
    fun start() = synchronized(monitor) {
        if (!stopped && timer == null) timer = control.scheduleAtFixedRate({ request() }, 2_000, 2_000, TimeUnit.MILLISECONDS)
    }
    fun stop(): CompletableFuture<Unit> = synchronized(monitor) {
        stopped = true
        timer?.cancel(false)
        timer = null
        settled(listOfNotNull(pumping, pumpAgain))
    }
    fun receive(trigger: Trigger): String {
        check(!closing()) { "Orchestrator is stopping" }
        val result = receiveTrigger(trigger)
        if (result == "stored") request()
        return result
    }
    fun request() {
        pump().whenComplete { _, failure ->
            if (failure == null) {
                if (health.get()?.state == "error" && !aborted()) health.set(Health("ready", "Orchestrator is ready", now()))
            } else {
                val cause = if (failure is CompletionException) failure.cause ?: failure else failure
                health.set(Health("error", "A pass failed: Error: " + (cause.message ?: cause.javaClass.simpleName), now()))
            }
        }
    }
    fun pump(): CompletableFuture<Unit> {
        if (!configured() || closing()) return CompletableFuture.completedFuture(Unit)
        return synchronized(monitor) {
            val current = pumping
            if (current == null) {
                val result = CompletableFuture<Unit>()
                pumping = result
                control.execute {
                    var failure: Throwable? = null
                    try { effects.kick(); if (!closing()) evaluateDue() } catch (error: Throwable) { failure = error }
                    synchronized(monitor) {
                        pumping = null
                        if (failure == null) result.complete(Unit) else result.completeExceptionally(failure)
                    }
                }
                result
            } else {
                pumpAgain ?: CompletableFuture<Unit>().also { next ->
                    pumpAgain = next
                    current.whenComplete { _, _ ->
                        synchronized(monitor) { pumpAgain = null }
                        pump().whenComplete { _, failure ->
                            if (failure == null) next.complete(Unit) else next.completeExceptionally(failure)
                        }
                    }
                }
            }
        }
    }
    fun idle(): CompletableFuture<Unit> {
        val result = CompletableFuture<Unit>()
        fun checkNext() {
            val running = synchronized(monitor) { listOfNotNull(pumping, pumpAgain) }
            settled(running).whenComplete { _, _ ->
                effects.idle().whenComplete { _, failure ->
                    if (failure != null) result.completeExceptionally(failure)
                    else if (synchronized(monitor) { pumping == null && pumpAgain == null }) result.complete(Unit)
                    else control.execute { checkNext() }
                }
            }
        }
        checkNext()
        return result
    }
    private fun settled(futures: List<CompletableFuture<Unit>>): CompletableFuture<Unit> =
        CompletableFuture.allOf(*futures.map { it.handle { _, _ -> Unit } }.toTypedArray()).thenApply { Unit }
}
