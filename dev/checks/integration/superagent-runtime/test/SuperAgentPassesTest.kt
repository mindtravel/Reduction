package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.plugin.harness.superagent.core.KotlinReplaySession
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Passes
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class SuperAgentPassesTest {
    @get:Rule val directory=TemporaryFolder()
    private inner class Fixture : AutoCloseable {
        val store=Store(JdbcSqliteDatabase(File(directory.root,"db")))
        val loop=Executors.newSingleThreadScheduledExecutor()
        val board=HealthBoard()
        val effects=Effects(store,board,control=loop)
        val configured=AtomicBoolean(true);val closing=AtomicBoolean()
        val health=board.claim("runtime",Health("ready","ready"))
        val corpus=JSONObject(requireNotNull(javaClass.getResourceAsStream("/superagent/upstream-conformance.json")).bufferedReader().use { it.readText() })
        val session=KotlinReplaySession(corpus.getJSONArray("cases").getJSONObject(0).getJSONObject("initial"),store)
        val before=AtomicReference<() -> Unit>({})
        val passes=Passes(session.engine::receive,{before.get().invoke();session.engine.evaluateDue()},
            effects,health,loop,configured::get,closing::get)
        val release=CountDownLatch(1)
        fun trigger()=Trigger("one","reference",listOf(ThreadRef("reference","main")),ActorRef("reference","operator"),
            true,"2026-11-30T00:00:00.000Z","Work",emptyMap(),"direct")
        override fun close(){
            closing.set(true);release.countDown();await(passes.stop());await(effects.drain());effects.close()
            loop.shutdown();check(loop.awaitTermination(5,TimeUnit.SECONDS));store.close()
        }
    }
    @Test fun concurrentPumpRequestsShareOneFollowup() = Fixture().use { h ->
        val entered=CountDownLatch(1);val calls=AtomicInteger()
        h.before.set { if(calls.incrementAndGet()==1){entered.countDown();check(h.release.await(3,TimeUnit.SECONDS))} }
        h.session.engine.receive(h.trigger())
        val first=h.passes.pump();assertTrue(entered.await(3,TimeUnit.SECONDS))
        val second=h.passes.pump();val third=h.passes.pump();assertSame(second,third)
        h.release.countDown();await(first);await(second);await(h.passes.idle())
        assertEquals(2,calls.get());assertNotNull(h.store.threads.get("reference:main")!!.evaluating)
    }
    @Test fun setupHoldsEvaluationButReceptionStillPersists() = Fixture().use { h ->
        h.configured.set(false)
        assertEquals("stored",h.passes.receive(h.trigger()));await(h.passes.idle())
        assertEquals(listOf("one"),h.store.threads.get("reference:main")!!.pending)
        assertNull(h.session.engine.candidate("one"))
        h.configured.set(true);await(h.passes.pump())
        assertNotNull(h.session.engine.candidate("one"))
    }
    @Test fun aLaterSuccessfulPassClearsTheRuntimeError() = Fixture().use { h ->
        h.before.set { error("evaluation failed") }
        h.passes.request();await(h.passes.idle())
        assertEquals("error",h.health.get()!!.state)
        assertTrue(h.health.get()!!.detail.contains("evaluation failed"))
        h.before.set {};h.passes.request();await(h.passes.idle())
        assertEquals("ready",h.health.get()!!.state)
    }
    @Test fun stopWaitsForTheCurrentPassAndClosingRejectsNewTriggers() = Fixture().use { h ->
        val entered=CountDownLatch(1)
        h.before.set { entered.countDown();check(h.release.await(3,TimeUnit.SECONDS)) }
        h.passes.pump();assertTrue(entered.await(3,TimeUnit.SECONDS))
        h.closing.set(true);val stopped=h.passes.stop();assertFalse(stopped.isDone)
        try { h.passes.receive(h.trigger());fail("Closing runtime accepted a trigger") } catch (_: IllegalStateException) {}
        h.release.countDown();await(stopped);assertNull(h.store.triggers.get("one"))
    }
}
