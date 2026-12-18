package com.mindtravel.reduction.plugin.harness.superagent.core


import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.junit.Assert.*
import org.junit.Test

/** Runs the production Kotlin model/query/store code; no replacement Engine. */
class SuperAgentDomainTest {
    @Test fun storageCopiesAndRollbackPreserveEveryAggregateAndOrdering() {
        val repo = MemoryRepositories()
        val trigger = Trigger("input", "chat", listOf(ThreadRef("chat", "main")), ActorRef("chat", "user"),
            true, "2026-11-30T00:00:00.000Z", "Work", mapOf("nested" to mutableListOf("first")))
        val thread = AgentThread("chat:main", trigger.threads.first(), trigger.at, pending = mutableListOf(trigger.id))
        val mandate = Mandate("explicit", "v1", mapOf("via" to "addressed", "addressed" to "direct"), trigger.actor, "Work")
        fun ticket(id: String) = Ticket(id, "Work", "d", mandate, mutableListOf(), mutableListOf(), mutableListOf(),
            mutableListOf(), trigger.at, trigger.at, Origin(trigger.id, listOf(trigger.id)))
        val first = ticket("first")
        repo.triggers.save(trigger)
        repo.threads.save(thread)
        repo.tickets.save(first)
        repo.tickets.save(ticket("second"))
        assertEquals(listOf("second", "first"), repo.tickets.list().map { it.id })
        repo.tickets.save(first.copy(title = "Updated"))
        assertEquals(listOf("second", "first"), repo.tickets.list().map { it.id })
        thread.pending.clear()
        assertEquals(listOf("input"), repo.threads.get(thread.key)!!.pending)
        repo.threads.get(thread.key)!!.pending.clear()
        assertEquals(listOf("input"), repo.threads.get(thread.key)!!.pending)
        @Suppress("UNCHECKED_CAST")
        (trigger.meta["nested"] as MutableList<String>).add("must not escape")
        assertEquals(listOf("first"), repo.triggers.get(trigger.id)!!.meta["nested"])

        try {
            repo.atomic {
                repo.triggers.save(trigger.copy(text = "changed"))
                repo.triggers.saveDisposition(trigger.id, TriggerDisposition(mutableListOf("first"), trigger.at))
                repo.threads.save(thread)
                repo.tickets.save(ticket("third"))
                repo.decisions.save(Decision("d", "e", thread.key, listOf(trigger.id), "v1",
                    trigger.at, "accept", listOf(Reason("said")), "explicit"))
                error("rollback")
            }
            fail("The transaction must throw")
        } catch (e: IllegalStateException) { assertEquals("rollback", e.message) }
        assertEquals("Work", repo.triggers.get(trigger.id)!!.text)
        assertNull(repo.triggers.disposition(trigger.id))
        assertEquals(listOf("input"), repo.threads.get(thread.key)!!.pending)
        assertEquals(listOf("second", "first"), repo.tickets.list().map { it.id })
        assertNull(repo.decisions.get("d"))
    }
}
