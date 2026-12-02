package com.mindtravel.reduction.superagent.contract

import com.mindtravel.reduction.superagent.core.*
import com.mindtravel.reduction.superagent.core.Thread as AgentThread
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Runs the production Kotlin model/query/store code; no replacement Engine. */
class SuperAgentDomainTest {
    private val corpus = JSONObject(requireNotNull(javaClass.getResourceAsStream("/superagent/upstream-conformance.json"))
        .bufferedReader().use { it.readText() })

    @Test fun stageAndRetryMatchAllRecordedUpstreamPriorityCases() {
        val cases = corpus.getJSONArray("cases")
        val case = (0 until cases.length()).map { cases.getJSONObject(it) }.single { it.getString("id") == "SA-016" }
        val steps = case.getJSONArray("steps")
        assertEquals(24, steps.length())
        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            val ticket = Ticket.fromJson(step.getJSONArray("args").getJSONObject(0))
            when (step.getString("method")) {
                "ticketStage" -> same("SA-016 step $i", step.getJSONObject("result"), ticketStage(ticket).toJson())
                "canRetry" -> assertEquals("SA-016 step $i", step.getBoolean("result"), canRetry(ticket))
                else -> fail("Unexpected upstream pure query")
            }
        }
    }

    @Test fun allRecordedAggregatesSurviveNativeCodecAndRepositoryRoundTrips() {
        val cases = corpus.getJSONArray("cases")
        var snapshots = 0
        for (c in 0 until cases.length()) {
            val case = cases.getJSONObject(c)
            val steps = case.getJSONArray("steps")
            for (s in 0 until steps.length()) {
                val expected = steps.getJSONObject(s).getJSONObject("expected")
                val store = MemoryRepositories()
                val label = case.getString("id") + " step " + (s + 1)
                for (raw in objects(expected, "triggers")) {
                    val record = raw.optJSONObject("record")
                    if (record != null) {
                        val parsed = Trigger.fromJson(record)
                        store.triggers.save(parsed)
                        same("$label trigger", record, store.triggers.get(parsed.id)!!.toJson())
                    }
                    raw.optJSONObject("disposition")?.let {
                        store.triggers.saveDisposition(raw.getString("id"), TriggerDisposition.fromJson(it))
                        same("$label disposition", it, store.triggers.disposition(raw.getString("id"))!!.toJson())
                    }
                }
                for (raw in objects(expected, "threads")) {
                    val parsed = AgentThread.fromJson(raw)
                    store.threads.save(parsed)
                    same("$label thread", raw, store.threads.get(parsed.key)!!.toJson())
                }
                for (row in objects(expected, "tickets")) {
                    val raw = row.getJSONObject("record")
                    val parsed = Ticket.fromJson(raw)
                    store.tickets.save(parsed)
                    val loaded = store.tickets.get(parsed.id)!!
                    same("$label ticket", raw, loaded.toJson())
                    same("$label stage", row.getJSONObject("stage"), ticketStage(loaded).toJson())
                    assertEquals("$label retry", row.getBoolean("canRetry"), canRetry(loaded))
                    assertEquals("$label waitsForPerson", row.getBoolean("waitsForPerson"), waitsForPerson(loaded))
                }
                for (raw in objects(expected, "decisions")) {
                    val parsed = Decision.fromJson(raw)
                    store.decisions.save(parsed)
                    same("$label decision", raw, store.decisions.get(parsed.id)!!.toJson())
                }
                snapshots++
            }
        }
        assertEquals(160, snapshots)
    }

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

    private fun objects(value: JSONObject, field: String): List<JSONObject> =
        value.getJSONArray(field).let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
    private fun same(label: String, expected: JSONObject, actual: JSONObject) =
        assertTrue("$label\nexpected=$expected\nactual=$actual", expected.similar(actual))
}
