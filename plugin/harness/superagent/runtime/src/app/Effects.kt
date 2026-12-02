/* Kotlin port of pinned SuperAgent app/effects.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthEntry
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class Later(message: String) : RuntimeException(message)
const val FAILURES_BEFORE_ERROR = 3
enum class EffectKind { assessment, launch, delivery, relay, notice, reply }
data class EffectOptions(
    val limit: () -> Int = { 1 },
    val retryInitialMs: Long = 2_000,
    val retryMaximumMs: Long = 60_000,
    val ordered: Boolean = false,
    val quiet: Boolean = false
)

/**
 * Durable queue; its control thread corresponds to the upstream event loop.
 * Handlers return immediately with asynchronous work. Store locks are never held
 * while waiting for a handler, and kicks are scheduled after the enclosing commit.
 */
class Effects(private val store: Store, private val board: HealthBoard,
              private val now: () -> Long = System::currentTimeMillis,
              control: ExecutorService? = null) : AutoCloseable {
    private data class Handler(val run: (JSONObject, String) -> CompletionStage<Unit>, val options: EffectOptions, val health: HealthEntry)
    private data class Row(val key: String, val value: String, val seq: Long, val generation: Long, val attempts: Long, val due: Long)
    private data class Task(val kind: EffectKind, val key: String, val done: CompletableFuture<Unit>)
    private data class Waiter(val kind: EffectKind?, val done: CompletableFuture<Unit>)
    private val registration = Any()
    private val scheduling = Any()
    private val handlers = linkedMapOf<EffectKind, Handler>()
    private val loopThread = AtomicReference<Thread>()
    private val ownsLoop = control == null
    private val loop = control ?: Executors.newSingleThreadExecutor { work ->
        Thread(work, "superagent-effects").apply { isDaemon = true; loopThread.set(this) }
    }
    private val tasks = linkedSetOf<Task>() // control-thread owned
    private val waiters = mutableListOf<Waiter>() // control-thread owned
    private val broken = mutableSetOf<EffectKind>() // control-thread owned
    private val seq = AtomicLong(store.sql { it.query("SELECT IFNULL(MAX(seq),0) FROM effect").single().long(0) })
    private val scheduled = AtomicBoolean()
    private val disposed = AtomicBoolean()
    private val drained = CompletableFuture<Unit>()
    @Volatile private var started = false
    @Volatile private var stopped = false

    fun enqueue(kind: EffectKind, key: String, payload: JSONObject) {
        store.sql { db ->
            db.execute("INSERT INTO effect(kind,key,value,seq,due,since) VALUES(?,?,?,?,?,?) " +
                "ON CONFLICT(kind,key) DO UPDATE SET value=excluded.value,generation=generation+1,attempts=0,error='',due=excluded.due",
                kind.name, key, jsonText(payload), seq.incrementAndGet(), now(), instantTime(Instant.ofEpochMilli(now())))
            store.afterCommit(::kick)
        }
    }
    fun handle(kind: EffectKind, options: EffectOptions = EffectOptions(), run: (JSONObject, String) -> CompletionStage<Unit>) {
        synchronized(registration) {
            check(kind !in handlers) { "The " + kind.name + " effects already have a handler" }
            handlers[kind] = Handler(run, options, board.claim(kind.name))
        }
        report(kind)
        kick()
    }
    fun pending(kind: EffectKind, key: String? = null): Boolean = store.sql { db ->
        if (key == null) db.query("SELECT 1 FROM effect WHERE kind=? LIMIT 1", kind.name).isNotEmpty()
        else db.query("SELECT 1 FROM effect WHERE kind=? AND key=?", kind.name, key).isNotEmpty()
    }
    fun cancel(kind: EffectKind, key: String) {
        store.sql { db ->
            db.execute("DELETE FROM effect WHERE kind=? AND key=?", kind.name, key)
            store.afterCommit { report(kind) }
        }
    }
    fun start() { started = true; kick() }
    fun kick() {
        if (disposed.get()) return
        store.afterCommit {
            if (!disposed.get() && scheduled.compareAndSet(false, true)) {
                if (!post { scheduled.set(false); dispatch(); finishWaiters() }) scheduled.set(false)
            }
        }
    }
    fun idle(kind: EffectKind? = null): CompletableFuture<Unit> {
        if (disposed.get()) return CompletableFuture.completedFuture(Unit)
        val result = CompletableFuture<Unit>()
        if (!post { waiters.add(Waiter(kind, result)); dispatch(); finishWaiters() }) result.complete(Unit)
        return result
    }
    fun drain(): CompletableFuture<Unit> {
        stopped = true
        if (disposed.get()) return drained
        post { finishWaiters() }
        return drained
    }
    private fun finishWaiters() {
        val iterator = waiters.iterator()
        while (iterator.hasNext()) {
            val waiter = iterator.next()
            if (tasks.none { waiter.kind == null || it.kind == waiter.kind }) { iterator.remove(); waiter.done.complete(Unit) }
        }
        if (stopped && tasks.isEmpty()) drained.complete(Unit)
    }
    private fun dispatch() {
        if (!started || stopped) return
        val entries = synchronized(registration) { handlers.toList() }
        for ((kind, handler) in entries) {
            try {
                val running = tasks.filter { it.kind == kind }.map { it.key }.toSet()
                val rows = store.sql { db ->
                    val result = if (handler.options.ordered)
                        db.query("SELECT key,value,seq,generation,attempts,due FROM effect WHERE kind=? ORDER BY seq LIMIT 1", kind.name)
                    else db.query("SELECT key,value,seq,generation,attempts,due FROM effect WHERE kind=? AND due<=? ORDER BY seq LIMIT ?",
                        kind.name, now(), 16 + running.size)
                    result.map { Row(it.text(0), it.text(1), it.long(2), it.long(3), it.long(4), it.long(5)) }
                }
                val ready = if (handler.options.ordered && running.isNotEmpty()) emptyList() else rows.filter { it.due <= now() && it.key !in running }
                var room = if (ready.isEmpty()) 0 else (if (handler.options.ordered) minOf(1, handler.options.limit()) else handler.options.limit()) - running.size
                for (row in ready) {
                    if (room-- <= 0 || stopped) break
                    run(kind, handler, row)
                }
                if (broken.remove(kind)) report(kind)
            } catch (failure: Throwable) { failed(kind, failure) }
        }
    }
    private fun run(kind: EffectKind, handler: Handler, row: Row) {
        val task = Task(kind, row.key, CompletableFuture())
        tasks.add(task)
        val work = try { handler.run(JSONObject(row.value), row.key) }
            catch (failure: Throwable) { CompletableFuture<Unit>().also { it.completeExceptionally(failure) } }
        work.whenComplete { _, failure ->
            post {
                try { settle(kind, handler, row, failure?.let(::unwrap)) }
                catch (error: Throwable) { failed(kind, error) }
                finally { tasks.remove(task); task.done.complete(Unit); kick() }
            }
        }
    }
    private fun settle(kind: EffectKind, handler: Handler, row: Row, failure: Throwable?) {
        val own = "kind=? AND key=? AND seq=? AND generation=?"
        val identity = arrayOf<Any?>(kind.name, row.key, row.seq, row.generation)
        if (failure == null) store.sql { it.execute("DELETE FROM effect WHERE $own", *identity) }
        else if (stopped) return
        else if (failure is Later) store.sql {
            it.execute("UPDATE effect SET due=? WHERE $own", now() + handler.options.retryInitialMs, *identity)
        } else {
            val factor = 1L shl minOf(row.attempts, 16).toInt()
            val delay = minOf(handler.options.retryMaximumMs, handler.options.retryInitialMs * factor)
            store.sql { it.execute("UPDATE effect SET attempts=attempts+1,error=?,due=? WHERE $own",
                errorText(failure).take(1000), now() + delay, *identity) }
        }
        if (!stopped) report(kind)
    }
    private fun failed(kind: EffectKind, failure: Throwable) {
        broken.add(kind)
        synchronized(registration) { handlers[kind] }?.health?.set(
            Health("error", "The effect queue failed: " + errorText(failure), instantTime(Instant.ofEpochMilli(now()))))
    }
    private fun report(kind: EffectKind) {
        val handler = synchronized(registration) { handlers[kind] } ?: return
        val row = store.sql { it.query("SELECT COUNT(*),COALESCE(MIN(since),''),COALESCE(MAX(attempts),0)," +
            "COALESCE((SELECT error FROM effect WHERE kind=? AND attempts>0 ORDER BY seq DESC LIMIT 1),'') " +
            "FROM effect WHERE kind=?", kind.name, kind.name).single() }
        val waiting = row.long(0)
        val failing = row.long(2) >= FAILURES_BEFORE_ERROR && !handler.options.quiet
        val detail = if (waiting > 0) "$waiting waiting since " + row.text(1) else "Nothing waiting"
        handler.health.set(Health(if (failing) "error" else "ready",
            if (failing) detail + "; the last failure: " + row.text(3) else detail, instantTime(Instant.ofEpochMilli(now()))))
    }
    override fun close() {
        val ending = drain()
        check(ending.isDone || Thread.currentThread() !== loopThread.get()) { "Await drain outside the effects control thread" }
        ending.join()
        synchronized(scheduling) { if (disposed.compareAndSet(false, true) && ownsLoop) loop.shutdown() }
    }
    private fun post(action: () -> Unit): Boolean = synchronized(scheduling) {
        if (disposed.get()) false else {
            loop.execute {
                loopThread.compareAndSet(null, Thread.currentThread())
                check(Thread.currentThread() === loopThread.get()) { "Effects requires a single-thread control executor" }
                action()
            }
            true
        }
    }
    private fun unwrap(failure: Throwable): Throwable =
        if (failure is CompletionException && failure.cause != null) unwrap(failure.cause!!) else failure
    private fun errorText(failure: Throwable) = "Error: " + (failure.message ?: failure.javaClass.simpleName)
}
