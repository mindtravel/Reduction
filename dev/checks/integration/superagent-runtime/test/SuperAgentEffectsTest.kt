package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectOptions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Later
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** Port of upstream tests/effects.spec.ts, against real SQLite and asynchronous handlers. */
class SuperAgentEffectsTest {
    @get:Rule val directory = TemporaryFolder()
    private fun env(name: String = "state.sqlite3") = EffectFixture(File(directory.root, name))
    private fun text(value: String) = JSONObject().put("text", value)

    @Test fun commitRunsOnceAndRollbackLaunchesNothing() = env().use { h ->
        val called = LinkedBlockingQueue<String>()
        h.effects.handle(EffectKind.relay) { _, key -> called.add(key); done() }
        h.effects.start()
        h.store.atomic {
            h.effects.enqueue(EffectKind.relay, "kept", text("a"))
            assertNull("EF01 must wait for the physical transaction", called.poll(100, TimeUnit.MILLISECONDS))
        }
        try {
            h.store.atomic { h.effects.enqueue(EffectKind.relay, "discarded", text("b")); error("rollback") }
        } catch (error: IllegalStateException) { assertEquals("rollback", error.message) }
        await(h.effects.idle())
        assertEquals(listOf("kept"), called.toList())
        assertFalse(h.effects.pending(EffectKind.relay))
    }
    @Test fun runningOldGenerationCannotDeleteTheLatestPayload() = env().use { h ->
        val hold = h.hold()
        val called = LinkedBlockingQueue<String>()
        h.effects.handle(EffectKind.relay) { payload, _ ->
            val value = payload.getString("text"); called.add(value)
            if (value == "first") hold else done()
        }
        h.effects.start()
        h.effects.enqueue(EffectKind.relay, "k", text("first"))
        assertEquals("first", called.poll(3, TimeUnit.SECONDS))
        h.store.atomic {
            h.effects.enqueue(EffectKind.relay, "k", text("second"))
            h.effects.enqueue(EffectKind.relay, "k", text("third"))
        }
        assertEquals(2L, h.row("relay", "k").getValue("generation"))
        hold.complete(Unit); await(h.effects.idle())
        assertEquals(listOf("third"), called.toList())
        assertFalse(h.effects.pending(EffectKind.relay))
    }
    @Test fun kindLimitsControlConcurrentAttemptsAndZeroHoldsNewWork() = env().use { h ->
        val room = AtomicInteger(2)
        val holds = ConcurrentHashMap<String, CompletableFuture<Unit>>()
        val called = LinkedBlockingQueue<String>()
        h.effects.handle(EffectKind.launch, EffectOptions(limit = room::get)) { _, key ->
            val hold = h.hold(); holds[key] = hold; called.add(key); hold
        }
        h.store.atomic { for (id in listOf("a","b","c")) h.effects.enqueue(EffectKind.launch, id, text(id)) }
        h.effects.start()
        assertEquals("a", called.poll(3, TimeUnit.SECONDS)); assertEquals("b", called.poll(3, TimeUnit.SECONDS))
        room.set(0)
        holds.getValue("a").complete(Unit)
        holds.getValue("b").complete(Unit)
        await(h.effects.idle())
        assertTrue(called.isEmpty())
        assertTrue(h.effects.pending(EffectKind.launch, "c"))
        room.set(1); h.effects.kick()
        assertEquals("c", called.poll(3, TimeUnit.SECONDS))
        holds.getValue("c").complete(Unit); await(h.effects.idle())
    }
    @Test fun updatingAWaitingPayloadKeepsItsQueuePosition() = env().use { h ->
        val called = CopyOnWriteArrayList<String>()
        val room = AtomicInteger()
        h.effects.handle(EffectKind.launch, EffectOptions(limit = room::get)) { _, key -> called.add(key); done() }
        h.effects.start()
        h.store.atomic {
            h.effects.enqueue(EffectKind.launch, "first", text("a"))
            h.effects.enqueue(EffectKind.launch, "second", text("b"))
            h.effects.enqueue(EffectKind.launch, "first", text("c"))
        }
        await(h.effects.idle()); assertTrue(called.isEmpty())
        room.set(1); await(h.effects.idle())
        assertEquals(listOf("first","second"), called.toList())
    }
    @Test fun retriesBackOffAndHealthRecoversAfterThreeFailures() = env().use { h ->
        val fail = AtomicBoolean(true)
        val calls = AtomicInteger()
        h.effects.handle(EffectKind.notice, EffectOptions(retryInitialMs = 1000, retryMaximumMs = 3000)) { _, _ ->
            calls.incrementAndGet()
            if (fail.get()) throw IllegalStateException("session busy")
            done()
        }
        h.effects.start(); h.effects.enqueue(EffectKind.notice, "n", text("a")); await(h.effects.idle())
        assertEquals("ready", h.board.all.getValue("notice").state)
        for (delay in listOf(1000L,2000L,3000L,3000L)) {
            h.clock.addAndGet(delay - 1); await(h.effects.idle()); val before = calls.get()
            h.clock.incrementAndGet(); await(h.effects.idle()); assertEquals(before + 1, calls.get())
            if (delay == 2000L) {
                assertEquals("error", h.board.all.getValue("notice").state)
                assertTrue(h.board.all.getValue("notice").detail.contains("Error: session busy"))
            }
        }
        fail.set(false); h.clock.addAndGet(3000); await(h.effects.idle())
        assertEquals("Nothing waiting", h.board.all.getValue("notice").detail)
        assertFalse(h.effects.pending(EffectKind.notice))
    }
    @Test fun drainWaitsForRealWorkAndPendingRowsSurviveReopen() {
        val file = File(directory.root, "restart.sqlite3")
        EffectFixture(file).use { h ->
            val entered = CountDownLatch(1)
            val hold = h.hold()
            h.effects.handle(EffectKind.relay) { _, _ -> entered.countDown(); hold }
            h.effects.start(); h.effects.enqueue(EffectKind.relay, "cut", text("a"))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val drained = h.effects.drain()
            h.effects.enqueue(EffectKind.relay, "later", text("b"))
            assertFalse(drained.isDone)
            hold.completeExceptionally(IllegalStateException("aborted")); await(drained)
            assertEquals(0L, h.row("relay", "cut").getValue("attempts"))
        }
        EffectFixture(file).use { next ->
            val calls = CopyOnWriteArrayList<String>()
            next.effects.handle(EffectKind.relay) { _, key -> calls.add(key); done() }
            next.effects.start(); await(next.effects.idle())
            assertEquals(listOf("cut","later"), calls.toList())
        }
    }
    @Test fun laterDefersWithoutIncreasingFailureCount() = env().use { h ->
        val later = AtomicBoolean(true)
        val calls = AtomicInteger()
        h.effects.handle(EffectKind.launch, EffectOptions(retryInitialMs = 5000)) { _, _ ->
            calls.incrementAndGet(); if (later.get()) throw Later("paused"); done()
        }
        h.effects.start(); h.effects.enqueue(EffectKind.launch, "a", text("a")); await(h.effects.idle())
        assertEquals(0L, h.row("launch", "a").getValue("attempts"))
        later.set(false); h.clock.addAndGet(4999); await(h.effects.idle()); assertEquals(1, calls.get())
        h.clock.incrementAndGet(); await(h.effects.idle()); assertEquals(2, calls.get())
    }
    @Test fun orderedKindsDoNotPassAnEarlierBackoff() = env().use { h ->
        val fail = AtomicBoolean(true)
        val called = CopyOnWriteArrayList<String>()
        h.effects.handle(EffectKind.relay, EffectOptions(ordered = true, limit = { 4 }, retryInitialMs = 1000, retryMaximumMs = 1000)) { _, key ->
            called.add(key); if (key == "first" && fail.get()) error("offline"); done()
        }
        h.store.atomic { h.effects.enqueue(EffectKind.relay,"first",text("a")); h.effects.enqueue(EffectKind.relay,"second",text("b")) }
        h.effects.start(); await(h.effects.idle()); h.clock.addAndGet(1000); await(h.effects.idle())
        assertEquals(listOf("first","first"), called.toList())
        fail.set(false); h.clock.addAndGet(1000); await(h.effects.idle())
        assertEquals(listOf("first","first","first","second"), called.toList())
    }
    @Test fun quietFailuresStayReadyAndEmptyQueuesDoNotAskForSlots() = env().use { h ->
        val limits = AtomicInteger()
        h.effects.handle(EffectKind.delivery, EffectOptions(quiet = true, limit = { limits.incrementAndGet(); 4 },
            retryInitialMs = 1000, retryMaximumMs = 1000)) { _, _ -> error("Session gone") }
        h.effects.start(); await(h.effects.idle()); assertEquals(0, limits.get())
        h.effects.enqueue(EffectKind.delivery, "t", text("a"))
        repeat(4) { await(h.effects.idle()); h.clock.addAndGet(1000) }
        assertEquals("ready", h.board.all.getValue("delivery").state)
        assertEquals(4L, h.row("delivery", "t").getValue("attempts"))
    }
    @Test fun cancelAndRequeueWhileRunningUsesANewSequence() = env().use { h ->
        val entered = CountDownLatch(1); val hold = h.hold()
        val called = CopyOnWriteArrayList<String>()
        h.effects.handle(EffectKind.relay) { payload, _ ->
            called.add(payload.getString("text")); entered.countDown()
            if (called.size == 1) hold else done()
        }
        h.effects.start(); h.effects.enqueue(EffectKind.relay, "k", text("first")); assertTrue(entered.await(3, TimeUnit.SECONDS))
        val seq = h.row("relay", "k").getValue("seq")
        h.effects.cancel(EffectKind.relay, "k")
        assertFalse(hold.isDone)
        h.effects.enqueue(EffectKind.relay, "k", text("second"))
        assertTrue(h.row("relay", "k").getValue("seq") > seq)
        hold.complete(Unit); await(h.effects.idle())
        assertEquals(listOf("first","second"), called.toList())
    }
    @Test fun sequenceNumbersContinueBehindWaitingRowsAfterRestart() {
        val file = File(directory.root, "sequence.sqlite3")
        EffectFixture(file).use { h ->
            h.effects.enqueue(EffectKind.relay, "first", text("a"))
            h.effects.enqueue(EffectKind.relay, "second", text("b"))
        }
        EffectFixture(file).use { h ->
            val called = CopyOnWriteArrayList<String>()
            h.effects.enqueue(EffectKind.relay, "third", text("c"))
            h.effects.handle(EffectKind.relay, EffectOptions(ordered = true)) { _, key -> called.add(key); done() }
            h.effects.start(); await(h.effects.idle())
            assertEquals(listOf("first","second","third"), called.toList())
        }
    }
    @Test fun dispatchFailureIsReportedUntilDispatchRecovers() = env().use { h ->
        val broken = AtomicBoolean(true)
        h.effects.handle(EffectKind.relay, EffectOptions(limit = { if (broken.get()) error("database is locked"); 1 })) { _, _ -> done() }
        h.effects.start(); h.effects.enqueue(EffectKind.relay, "k", text("a")); await(h.effects.idle())
        assertEquals("The effect queue failed: Error: database is locked", h.board.all.getValue("relay").detail)
        assertEquals(0L, h.row("relay","k").getValue("attempts"))
        broken.set(false); await(h.effects.idle())
        assertEquals("Nothing waiting", h.board.all.getValue("relay").detail)
    }
    @Test fun aKindHasOneHandler() = env().use { h ->
        h.effects.handle(EffectKind.relay) { _, _ -> done() }
        try { h.effects.handle(EffectKind.relay) { _, _ -> done() }; fail("Duplicate handler") }
        catch (error: IllegalStateException) { assertTrue(error.message!!.contains("already have a handler")) }
    }
    @Test fun theSharedWorkspaceLoopDefersEffectsUntilTheCurrentCommandReturns() {
        val control=Executors.newSingleThreadExecutor()
        val store=Store(JdbcSqliteDatabase(File(directory.root,"shared-loop.sqlite3")))
        val effects=Effects(store,HealthBoard(),control=control)
        val observed=CopyOnWriteArrayList<String>()
        try {
            effects.handle(EffectKind.relay) { _,_->observed.add("effect");done() }
            effects.start()
            control.submit {
                store.atomic { effects.enqueue(EffectKind.relay,"k",text("a"));observed.add("transaction") }
                observed.add("after-transaction")
            }.get(3,TimeUnit.SECONDS)
            await(effects.idle())
            assertEquals(listOf("transaction","after-transaction","effect"),observed.toList())
        } finally {
            await(effects.drain());effects.close();control.shutdown()
            check(control.awaitTermination(3,TimeUnit.SECONDS));store.close()
        }
    }
}

internal fun done(): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
internal fun await(work: CompletionStage<Unit>) { work.toCompletableFuture().get(5, TimeUnit.SECONDS) }
internal class EffectFixture(file: File) : AutoCloseable {
    val clock = AtomicLong(Instant.parse("2026-09-09T00:00:00Z").toEpochMilli())
    val store = Store(JdbcSqliteDatabase(file))
    val board = HealthBoard()
    val effects = Effects(store, board, clock::get)
    private val holds = CopyOnWriteArrayList<CompletableFuture<*>>()
    fun <T> track(work: CompletableFuture<T>): CompletableFuture<T> = work.also { holds.add(it) }
    fun hold(): CompletableFuture<Unit> = track(CompletableFuture())
    fun row(kind: String, key: String): Map<String, Long> = store.sql { db ->
        val row = db.query("SELECT seq,generation,attempts,due FROM effect WHERE kind=? AND key=?", kind,key).single()
        mapOf("seq" to row.long(0),"generation" to row.long(1),"attempts" to row.long(2),"due" to row.long(3))
    }
    override fun close() {
        val drained = effects.drain()
        for (hold in holds) hold.completeExceptionally(Later("test cleanup"))
        await(drained); effects.close(); store.close()
    }
}
