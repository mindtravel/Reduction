/* Kotlin port of pinned SuperAgent src/core/part.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

import java.time.Instant

data class EngineOptions(
    val repo: Repositories,
    val policy: () -> Policy,
    val scope: SourceScope,
    val assessor: Assessor,
    val executor: Executor,
    val outbox: Outbox,
    val prepareTicket: ((Ticket, Outcome.Accept) -> Ticket)? = null,
    val now: () -> String = { instantTime(Instant.now()) },
    val emit: ((DomainEvent) -> Unit)? = null
)

internal abstract class EnginePart(protected val options: EngineOptions) {
    protected val repo get() = options.repo
    protected fun now() = options.now()
    protected fun policy() = options.policy()
    protected fun owners(trigger: Trigger) = followupOwners(trigger, repo)
    protected fun leftToWorkers(trigger: Trigger) {
        val owners = owners(trigger)
        if (owners.isNotEmpty()) throw UserError("workerDecides", mapOf("tickets" to owners.joinToString(", ")))
    }
    protected fun handBack(ticketId: String, trigger: Trigger, reason: String): Boolean {
        val decided = ticketId in owners(trigger)
        val disposition = repo.triggers.disposition(trigger.id) ?: TriggerDisposition(mutableListOf(), now())
        disposition.handbacks = (disposition.handbacks.orEmpty() + Handback(ticketId, reason, now())).toMutableList()
        repo.triggers.saveDisposition(trigger.id, disposition)
        return decided && owners(trigger).isEmpty() && queueForEval(trigger)
    }
    protected fun takeUp(ticketId: String, triggerId: String) {
        val disposition = repo.triggers.disposition(triggerId) ?: return
        if (disposition.acked?.contains(ticketId) != true) {
            disposition.acked = (disposition.acked.orEmpty() + ticketId).toMutableList()
            repo.triggers.saveDisposition(triggerId, disposition)
        }
    }
    protected fun queueForEval(trigger: Trigger): Boolean {
        val primary = thread(trigger.threads.first())
        if (trigger.id in primary.pending || primary.evaluating?.triggerIds?.contains(trigger.id) == true) return false
        primary.pending.add(trigger.id)
        repo.threads.save(primary)
        return true
    }
    protected fun emit(type: String, data: NativeData) { options.emit?.invoke(DomainEvent(type, now(), data)) }
    protected fun requireTicket(ticketId: String) = repo.tickets.get(ticketId) ?: throw UserError("unknownTicket")
    protected fun thread(ref: ThreadRef): Thread = repo.threads.get(threadKey(ref)) ?: Thread(threadKey(ref), ref, now())
    protected fun ticketsOnThread(thread: Thread) = thread.subscriptions.mapNotNull(repo.tickets::get)
    protected fun source(ticket: Ticket) = repo.triggers.get(ticket.origin.triggerId)
    protected fun reaches(ticket: Ticket, trigger: Trigger, context: Boolean = true) =
        reached(ticket, trigger, repo.threads::get, context)
}
