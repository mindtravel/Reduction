package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.*
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RequestCorrectionTest {
    @get:Rule val root = TemporaryFolder()

    private class Scenario(val store: Store) {
        // Run these same observations on f449992c, where intake went directly to Engine.
        // Only a missing adapter selects the old path. A broken adapter must fail the test.
        private val correction = try {
            Class.forName(Store::class.java.packageName + ".RequestCorrectionKt")
        } catch (_: ClassNotFoundException) { null }
        val launches = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val engine = Engine(EngineOptions(store, policy = { object : Policy {
            override val version = "v1"
            override val paused = false
            override val evalTimeoutMs = 60_000L
            override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>) =
                GateResult(true, "explicit", mapOf("via" to "addressed", "addressed" to "direct"))
            override fun revalidate(mandate: Mandate) = true
            override fun admitsInferred(rules: List<String>) = false
        } }, scope = SourceScope { _, _ -> ScopeResult(true) },
            assessor = object : Assessor { override fun request(candidate: Candidate) = Unit },
            executor = object : Executor {
                override fun start(ticket: Ticket, assignment: Assignment) { launches.add(ticket.id) }
                override fun deliver(ticket: Ticket, assignment: Assignment) = Unit
                override fun stop(ticket: Ticket, assignment: Assignment, reason: String) { stopped.add(ticket.id) }
            }, outbox = object : Outbox {
                override fun send(message: OutboundMessage) = Unit
                override fun status(id: String): String? = null
                override fun withdraw(id: String) = Unit
            }, prepareTicket = { ticket, _ ->
                try {
                    correction?.getMethod("requireCurrentRequest", Store::class.java, Ticket::class.java)
                        ?.invoke(null,store,ticket)
                } catch (error: java.lang.reflect.InvocationTargetException) { throw error.targetException }
                ticket
            }))
        fun receive(id:String, text:String, second:Int, conversation:String="conversation", binding:String="binding",
                    actor:String="person", attachments:List<String> = emptyList()) {
            val trigger = Trigger(id,"assistant",listOf(ThreadRef("assistant","thread-$id")),ActorRef("assistant",actor),
                true,instantTime(java.time.Instant.ofEpochSecond(1_800_000_000L + second)),text,
                mapOf("libraryId" to "library","conversationId" to conversation,"originMessageId" to id,
                    "workspaceId" to "workspace","workspaceBinding" to binding,"attachments" to attachments),addressed="direct")
            if (correction == null) engine.receive(trigger)
            else correction.getMethod("receiveConversation",Store::class.java,Engine::class.java,Trigger::class.java,String::class.java)
                .invoke(null,store,engine,trigger,null)
            assertEquals(text,store.triggers.get(id)?.text)
        }
        fun accept(id:String="original") = engine.decide(id,Outcome.Accept("工作","任务",AssessmentReason.Words("本人请求")))
    }

    private fun scenario(run: Scenario.()->Unit) {
        Store(JdbcSqliteDatabase(root.newFile())).use { store ->
            val s=Scenario(store)
            s.receive("original","整理报告",0)
            s.run()
        }
    }

    @Test fun RC01_Pending_RC02_Withdrawn_RC03_Refused() = scenario {
        receive("correction","说岔了，忽略",19)
        receive("correction","说岔了，忽略",19)
        val failure=runCatching { accept() }.exceptionOrNull()
        assertEquals(0,store.tickets.list().size)
        assertEquals(0,launches.size)
        assertNull(store.triggers.disposition("original")?.decisionId)
        assertTrue(failure is UserError)
        assertThrows(UserError::class.java) { accept("correction") }
    }

    @Test fun RC01_Pending_RC04_Queued_RC05_Stopped() = scenario {
        val id=accept().ticketId!!
        assertEquals("pending",latestAssignment(store.tickets.get(id)!!)?.state)
        receive("correction","刚才那条忽略吧",19)
        assertEquals("stopped",store.tickets.get(id)?.ended?.outcome)
        assertEquals(listOf(id),stopped)
        assertFalse(liveTicket(store.tickets.get(id)!!))
    }

    @Test fun RC01_Pending_RC06_Pending_RC04_Queued_RC07_Running() {
        for (follow in listOf<Scenario.()->Unit>(
            {receive("follow","还有多久？",19)},
            {receive("follow","不要忽略上一条",19)},
            {receive("follow","说岔了，忽略这一段，请继续执行",19)},
            {receive("follow","忽略上一条？",19)},
            {receive("follow","忽略上一条",19,conversation="another")},
            {receive("follow","忽略上一条",19,binding="other")},
            {receive("follow","忽略上一条",19,actor="other")},
            {receive("follow","忽略上一条",19,attachments=listOf("image"))},
            {receive("follow","忽略上一条",123)},
            {receive("other","另一个问题",0);receive("follow","忽略上一条",19)}
        )) scenario {
            follow()
            val id=accept().ticketId!!
            assertEquals(listOf(id),launches)
            engine.assignmentStarted(id,latestAssignment(store.tickets.get(id)!!)!!.id)
            assertNotNull(runningAssignment(store.tickets.get(id)!!))
        }
    }
}
