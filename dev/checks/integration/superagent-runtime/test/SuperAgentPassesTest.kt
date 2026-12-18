package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Passes
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assessor
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineOptions
import com.mindtravel.reduction.plugin.harness.superagent.core.Executor
import com.mindtravel.reduction.plugin.harness.superagent.core.GateResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outbox
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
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
        /** Admits every addressed request; the ports only accept calls, as these tests watch the passes, not the work. */
        val engine=Engine(EngineOptions(store,policy={ object : Policy {
            override val version="v1";override val paused=false;override val evalTimeoutMs=60_000L
            override fun gate(trigger:Trigger,thread:AgentThread,tickets:List<Ticket>)=
                GateResult(true,"explicit",mapOf("via" to "addressed","addressed" to "direct","source" to "reference"))
            override fun revalidate(mandate:Mandate)=true
            override fun admitsInferred(rules:List<String>)=true
        } },scope=SourceScope { _,_ -> ScopeResult(true) },
            assessor=object : Assessor { override fun request(candidate:Candidate) {};override fun release(evalId:String) {} },
            executor=object : Executor {
                override fun start(ticket:Ticket,assignment:Assignment) {}
                override fun deliver(ticket:Ticket,assignment:Assignment) {}
                override fun stop(ticket:Ticket,assignment:Assignment,reason:String) {}
            },outbox=object : Outbox {
                override fun send(message:OutboundMessage) {};override fun status(id:String):String?=null;override fun withdraw(id:String) {}
            },now={ "2026-11-30T00:00:00.000Z" }))
        val before=AtomicReference<() -> Unit>({})
        val passes=Passes(engine::receive,{before.get().invoke();engine.evaluateDue()},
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
        h.engine.receive(h.trigger())
        val first=h.passes.pump();assertTrue(entered.await(3,TimeUnit.SECONDS))
        val second=h.passes.pump();val third=h.passes.pump();assertSame(second,third)
        h.release.countDown();await(first);await(second);await(h.passes.idle())
        assertEquals(2,calls.get());assertNotNull(h.store.threads.get("reference:main")!!.evaluating)
    }
    @Test fun setupHoldsEvaluationButReceptionStillPersists() = Fixture().use { h ->
        h.configured.set(false)
        assertEquals("stored",h.passes.receive(h.trigger()));await(h.passes.idle())
        assertEquals(listOf("one"),h.store.threads.get("reference:main")!!.pending)
        assertNull(h.engine.candidate("one"))
        h.configured.set(true);await(h.passes.pump())
        assertNotNull(h.engine.candidate("one"))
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
