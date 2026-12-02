/* Kotlin port of pinned SuperAgent src/core/memory.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

import org.json.JSONObject

/** Serialized map entries ensure callers never mutate stored state through returned records. */
class MemoryRepositories : Repositories {
    private val triggerRows = linkedMapOf<String, String>()
    private val dispositions = linkedMapOf<String, String>()
    private val threadRows = linkedMapOf<String, String>()
    private val ticketRows = linkedMapOf<String, String>()
    private val decisionRows = linkedMapOf<String, String>()

    override fun <T> atomic(work: () -> T): T {
        val maps = listOf(triggerRows, dispositions, threadRows, ticketRows, decisionRows)
        val snapshot = maps.map { LinkedHashMap(it) }
        try { return work() } catch (failure: Throwable) {
            maps.forEachIndexed { i, map -> map.clear(); map.putAll(snapshot[i]) }
            throw failure
        }
    }
    override val triggers = object : TriggerRepository {
        override fun get(id: String) = triggerRows[id]?.let { Trigger.fromJson(JSONObject(it)) }
        override fun save(trigger: Trigger) { triggerRows[trigger.id] = trigger.toJson().toString() }
        override fun disposition(id: String) = dispositions[id]?.let { TriggerDisposition.fromJson(JSONObject(it)) }
        override fun saveDisposition(id: String, value: TriggerDisposition) { dispositions[id] = value.toJson().toString() }
    }
    override val threads = object : ThreadRepository {
        override fun get(key: String) = threadRows[key]?.let { Thread.fromJson(JSONObject(it)) }
        override fun save(thread: Thread) { threadRows[thread.key] = thread.toJson().toString() }
        override fun list() = threadRows.values.map { Thread.fromJson(JSONObject(it)) }
        override fun active() = list().filter { it.pending.isNotEmpty() || it.evaluating != null }
    }
    override val tickets = object : TicketRepository {
        override fun get(id: String) = ticketRows[id]?.let { Ticket.fromJson(JSONObject(it)) }
        override fun save(ticket: Ticket) { ticketRows[ticket.id] = ticket.toJson().toString() }
        override fun list() = ticketRows.values.reversed().map { Ticket.fromJson(JSONObject(it)) }
        override fun open() = list().filter(::liveTicket)
        override fun active() = list().filter {
            it.undelivered.isNotEmpty() || latestAssignment(it)?.state in listOf("pending", "running")
        }
    }
    override val decisions = object : DecisionRepository {
        override fun get(id: String) = decisionRows[id]?.let { Decision.fromJson(JSONObject(it)) }
        override fun save(decision: Decision) { decisionRows[decision.id] = decision.toJson().toString() }
        override fun byThread(key: String) = decisionRows.values.map { Decision.fromJson(JSONObject(it)) }.filter { it.threadKey == key }
    }
}
