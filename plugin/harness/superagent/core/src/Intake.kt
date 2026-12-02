/* Kotlin port of pinned SuperAgent src/core/intake.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

internal class Intake(options: EngineOptions, private val tickets: Tickets) : EnginePart(options) {
    fun receive(received: Trigger): String {
        val trigger = received.copy(at = isoTime(received.at))
        if (trigger.threads.isEmpty()) error("A trigger must belong to at least one thread")
        if (repo.triggers.get(trigger.id) != null) return "duplicate"
        val at = now()
        val filter = options.scope.scope(trigger.source, trigger.meta)
        if (!filter.listened) {
            repo.triggers.save(trigger)
            repo.triggers.saveDisposition(trigger.id, TriggerDisposition(mutableListOf(), at, filtered = Reason(requireNotNull(filter.reason))))
            return "filtered"
        }
        repo.triggers.save(trigger)
        val keys = trigger.threads.map(::threadKey)
        val reached = linkedMapOf<String, Pair<Ticket, Boolean>>()
        for (ref in trigger.threads) {
            val thread = thread(ref)
            if (thread.lastAt.isNullOrEmpty() || trigger.at > thread.lastAt!!) thread.lastAt = trigger.at
            thread.correlated = (thread.correlated + keys.filter { it != thread.key }).distinct().toMutableList()
            for (ticketId in thread.subscriptions) {
                val ticket = repo.tickets.get(ticketId)
                val followed = thread.context?.contains(ticketId) == true
                val resumes = trigger.human && ticket?.ended?.by != "human" && !followed
                if (ticket == null || !liveTicket(ticket) && !resumes) continue
                reached[ticketId] = ticket to (followed && (reached[ticketId]?.second ?: true))
            }
            repo.threads.save(thread)
        }
        for ((ticketId, pair) in reached) {
            tickets.addInput(pair.first, TicketInput(key("input", ticketId, "trigger", trigger.id), "trigger", at,
                triggerId = trigger.id, human = true.takeIf { trigger.human }, context = true.takeIf { pair.second }))
        }
        val fanout = reached.keys.toMutableList()
        val context = fanout.filter { reached.getValue(it).second }.takeIf { it.isNotEmpty() }?.toMutableList()
        repo.triggers.saveDisposition(trigger.id, TriggerDisposition(fanout, at, context = context))
        if (owners(trigger).isEmpty()) queueForEval(trigger)
        for (ticketId in fanout) tickets.wake(ticketId)
        emit("trigger.received", mapOf("triggerId" to trigger.id, "threads" to keys))
        return "stored"
    }
}
