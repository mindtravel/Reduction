/* Kotlin port of pinned SuperAgent src/core/tickets.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

import java.time.Instant

internal fun automatic(input: TicketInput?) = input?.kind == "note" || input?.kind == "trigger" && input.human != true
private fun readBefore(input: TicketInput, until: String): Boolean =
    if (!input.readRecorded) (input.deliveredAt?.takeIf { it > input.at } ?: input.at) <= until
    else !input.readAt.isNullOrEmpty() && input.readAt!! < until
private fun timestamp(value: String?): Long? = try { Instant.parse(value).toEpochMilli() } catch (_: Exception) { null }
private fun laterThan(a: String?, b: String?): Boolean = timestamp(a)?.let { aa -> timestamp(b)?.let { aa > it } } ?: false
private const val STATUS_REQUEST = "Report the current ticket status with orchestrator_report. This is a status-only request: do not resume implementation or perform external actions."

internal class Tickets(options: EngineOptions, private val replies: Replies) : EnginePart(options) {
    fun create(id: String, decisionId: String, mandate: Mandate, evaluation: Evaluation, outcome: Outcome.Accept, at: String) {
        val triggerIds = evaluation.triggerIds
        val primary = repo.triggers.get(evaluation.primary ?: triggerIds.last())
        var ticket = Ticket(id, outcome.title, decisionId, mandate, mutableListOf(), mutableListOf(), mutableListOf(),
            mutableListOf(), at, at, Origin(primary?.id ?: triggerIds.first(), triggerIds))
        for (triggerId in triggerIds) {
            val channel = repo.triggers.get(triggerId)?.channel ?: continue
            if (ticket.channels.none { it.toJson().toString() == channel.toJson().toString() }) ticket.channels.add(channel)
        }
        ticket = options.prepareTicket?.invoke(ticket, outcome) ?: ticket
        val assignment = newAssignment(ticket)
        repo.tickets.save(ticket)
        for (triggerId in triggerIds) for (ref in repo.triggers.get(triggerId)?.threads.orEmpty()) subscribe(id, ref)
        if (!outcome.acknowledgement.isNullOrEmpty() && primary != null) replies.acknowledgeAccepted(id, primary, outcome.acknowledgement)
        options.executor.start(requireTicket(id), assignment)
        emit("ticket.created", mapOf("ticketId" to id, "decisionId" to decisionId, "strength" to mandate.strength))
    }
    fun bind(ticketId: String, ref: ThreadRef, own: Boolean): Ticket {
        if (!liveTicket(requireTicket(ticketId))) throw UserError("ticketEnded")
        subscribe(ticketId, ref)
        val ticket = requireTicket(ticketId)
        val followed = threadKey(ref)
        val follow = ticket.follows?.find { it.thread == followed }
        if (follow != null) { follow.own = follow.own || own; follow.closed = null }
        else ticket.follows = (ticket.follows.orEmpty() + Follow(followed, own)).toMutableList()
        ticket.updatedAt = now()
        repo.tickets.save(ticket)
        return ticket
    }
    fun threadClosed(ref: ThreadRef, outcome: String, at: String) {
        val closed = threadKey(ref)
        for (ticket in repo.tickets.open()) {
            val follow = ticket.follows?.find { it.thread == closed && it.closed == null } ?: continue
            follow.closed = Close(at, outcome)
            repo.tickets.save(ticket)
            val done = followsDone(ticket) ?: continue
            if (unfinished(ticket, at)) continue
            val resumed = laterThan(latestAssignment(ticket)?.createdAt, at)
            end(ticket.id, "executor", done.outcome, if (resumed) now() else done.at)
        }
    }
    fun followsDone(ticket: Ticket): Close? {
        val follows = ticket.follows.orEmpty()
        val own = follows.filter { it.own }
        val counted = own.ifEmpty { follows }
        if (counted.isEmpty() || counted.any { it.closed == null }) return null
        return counted.map { it.closed!! }.sortedBy { it.at }.last()
    }
    fun attachable(ticketId: String, triggerId: String): Trigger {
        val trigger = repo.triggers.get(triggerId) ?: throw UserError("unknownTrigger")
        leftToWorkers(trigger)
        val current = requireTicket(ticketId)
        if (current.ended?.by == "human") throw UserError("ticketStopped")
        if (!liveTicket(current) && !policy().revalidate(current.mandate)) throw UserError("mandateRevoked")
        return trigger
    }
    fun attach(ticketId: String, trigger: Trigger, note: String? = null) {
        for (ref in trigger.threads) subscribe(ticketId, ref)
        val current = repo.triggers.disposition(trigger.id) ?: TriggerDisposition(mutableListOf(), now())
        val followed = current.context?.filter { it != ticketId }
        repo.triggers.saveDisposition(trigger.id, current.copy(
            fanout = (current.fanout + ticketId).distinct().toMutableList(),
            context = followed?.takeIf { it.isNotEmpty() }?.toMutableList(), requeued = null))
        val ticket = requireTicket(ticketId)
        val id = key("input", ticketId, "trigger", trigger.id)
        val existing = ticket.inputs.find { it.id == id }
        val at = now()
        fun input(inputId: String) = TicketInput(inputId, "trigger", at, triggerId = trigger.id,
            note = note?.takeIf { it.isNotEmpty() }, human = true.takeIf { trigger.human })
        if (existing?.kind != "trigger") addInput(ticket, input(id))
        else if (!note.isNullOrEmpty() && id in ticket.undelivered) {
            existing.note = note; ticket.updatedAt = at; repo.tickets.save(ticket)
        } else if (current.requeued == true || ticketId !in current.fanout || current.context?.contains(ticketId) == true || !liveTicket(ticket)) {
            addInput(ticket, input(key("input", ticketId, "trigger", trigger.id, "attached", at)))
        } else if (!note.isNullOrEmpty()) addInput(ticket, input(key("input", ticketId, "trigger", trigger.id, "note", note)))
    }
    fun requestStatus(ticketId: String): Boolean {
        val ticket = requireTicket(ticketId)
        if (!liveTicket(ticket) || runningAssignment(ticket)?.report?.state != "waiting") return false
        addInput(ticket, TicketInput("status:" + ticketId + ":" + ticket.updatedAt, "text", now(), text = STATUS_REQUEST))
        return true
    }
    fun stop(ticketId: String, reason: String? = null): Ticket {
        end(ticketId, "human", "stopped", now(), reason)
        return requireTicket(ticketId)
    }
    fun retry(ticketId: String): Ticket {
        val ticket = requireTicket(ticketId)
        val latest = latestAssignment(ticket)
        if (!canRetry(ticket) || latest == null) throw UserError("notRetryable")
        endAssignment(ticket, latest, "retried")
        requeueUntaken(ticket, latest)
        val assignment = newAssignment(ticket)
        ticket.updatedAt = now()
        repo.tickets.save(ticket)
        options.executor.stop(ticket, latest, "retried")
        options.executor.start(ticket, assignment)
        return ticket
    }
    fun retryOrFail(ticketId: String, assignmentId: String, reason: String): Ticket {
        val ticket = requireTicket(ticketId)
        if (!liveTicket(ticket)) return ticket
        val assignment = ticket.assignments.find { it.id == assignmentId } ?: latestAssignment(ticket) ?: return ticket
        if (ticket.assignments.any { it.endedReason == "autoRetry" }) {
            end(ticketId, "executor", "failed", now(), reason)
            return requireTicket(ticketId)
        }
        endAssignment(ticket, assignment, "autoRetry")
        requeueUntaken(ticket, assignment)
        val next = newAssignment(ticket)
        ticket.updatedAt = now()
        repo.tickets.save(ticket)
        options.executor.stop(ticket, assignment, "autoRetry")
        options.executor.start(ticket, next)
        emit("ticket.autoRetried", mapOf("ticketId" to ticketId, "reason" to reason))
        return requireTicket(ticketId)
    }
    fun markUnrelated(ticketId: String, thread: String, reason: String) {
        val ticket = requireTicket(ticketId)
        if (source(ticket)?.threads?.any { threadKey(it) == thread } == true) throw UserError("sourceThread")
        if (ticket.follows?.any { it.thread == thread } == true) throw UserError("followedThread")
        if (repo.threads.get(thread)?.subscriptions?.contains(ticketId) != true) throw UserError("notFollowing")
        dropSubscriptions(thread, "executor", ticketId, reason)
        for (trigger in triggersOf(ticket))
            if (trigger.threads.any { threadKey(it) == thread } && ticketId in owners(trigger)) handBack(ticketId, trigger, reason)
    }
    fun policyChanged(from: String, to: String, effects: Map<String, NativeData>) {
        val at = now()
        for (ticket in repo.tickets.open().sortedBy { it.createdAt }) {
            val effect = effects[ticket.id] ?: continue
            addInput(ticket, TicketInput(key("input", ticket.id, "policy", from, to, at), "policy-changed", at,
                from = from, to = to, effect = effect))
        }
    }
    fun dropSubscriptions(thread: String, by: String, ticketId: String? = null, reason: String? = null): Boolean {
        val current = repo.threads.get(thread) ?: return false
        val tickets = current.subscriptions.filter { ticketId == null || it == ticketId }
        if (tickets.isEmpty()) return false
        current.subscriptions = current.subscriptions.filter { it !in tickets }.toMutableList()
        repo.threads.save(current)
        for (id in tickets) {
            val ticket = repo.tickets.get(id) ?: continue
            if (ticket.follows?.any { it.thread == thread } != true) continue
            ticket.follows = ticket.follows!!.filter { it.thread != thread }.takeIf { it.isNotEmpty() }?.toMutableList()
            repo.tickets.save(ticket)
        }
        for (id in tickets) emit("thread.unsubscribed", buildMap {
            put("threadKey", current.key); put("ticketId", id); put("by", by)
            if (!reason.isNullOrEmpty()) put("reason", reason)
        })
        return true
    }
    fun addInput(ticket: Ticket, input: TicketInput) {
        if (ticket.inputs.any { it.id == input.id }) return
        ticket.inputs.add(input); ticket.updatedAt = now()
        val held = liveTicket(ticket) && automatic(input) && waitsForPerson(ticket)
        if (!held) ticket.undelivered.add(input.id)
        repo.tickets.save(ticket)
        if (!liveTicket(ticket) || held) return
        val running = runningAssignment(ticket)
        val latest = latestAssignment(ticket)
        if (running != null) options.executor.deliver(ticket, running)
        else if (latest?.state == "pending" && !waitsForPerson(ticket)) options.executor.start(ticket, latest)
    }
    fun wake(ticketId: String) {
        val ticket = repo.tickets.get(ticketId) ?: return
        if (liveTicket(ticket) || ticket.ended?.by == "human" || ticket.undelivered.isEmpty()) return
        val policy = policy()
        if (policy.paused) return
        if (!policy.revalidate(ticket.mandate)) { refuse(ticket); return }
        val first = ticket.undelivered.mapNotNull { id -> ticket.inputs.find { it.id == id } }
            .find { it.kind == "trigger" && it.human == true } ?: return
        val at = now()
        ticket.ended = null; ticket.updatedAt = at
        val assignment = newAssignment(ticket)
        val resumed = TicketInput(key("input", ticket.id, "resumed", first.triggerId!!), "resumed", at, triggerId = first.triggerId)
        ticket.inputs.add(resumed); ticket.undelivered.add(0, resumed.id)
        repo.tickets.save(ticket)
        options.executor.start(ticket, assignment)
        emit("ticket.resumed", mapOf("ticketId" to ticketId, "triggerId" to first.triggerId))
    }
    private fun triggersOf(ticket: Ticket, ids: List<String>? = null): List<Trigger> =
        ticket.inputs.filter { it.kind == "trigger" && (ids == null || it.id in ids) }.mapNotNull { it.triggerId?.let(repo.triggers::get) }
    private fun takenUp(ticket: Ticket, trigger: Trigger): Boolean {
        val acked = repo.triggers.disposition(trigger.id)?.acked
        return if (acked != null) ticket.id in acked else options.outbox.status(key("ack", trigger.id)) != null
    }
    private fun untaken(ticket: Ticket, ids: List<String>) =
        triggersOf(ticket, ids).filter { ticket.id in owners(it) && !takenUp(ticket, it) }
    private fun letGo(ticketId: String, waiting: List<Trigger>, left: List<Trigger>) {
        for (trigger in waiting + left) {
            val disposition = repo.triggers.disposition(trigger.id)
            if (disposition != null && ticketId in disposition.fanout) {
                disposition.fanout = disposition.fanout.filter { it != ticketId }.toMutableList()
                repo.triggers.saveDisposition(trigger.id, disposition)
            }
        }
        for (trigger in left) {
            val disposition = repo.triggers.disposition(trigger.id)
            val decision = disposition?.decisionId?.let(repo.decisions::get)
            val stopped = decision?.kind == "stop" && decision.ticketId == ticketId && disposition?.handbacks.isNullOrEmpty()
            val decided = decision != null && (settled(decision) || stopped)
            if (owners(trigger).isEmpty() && disposition?.acked.isNullOrEmpty() && !decided) queueForEval(trigger)
        }
    }
    private fun refuse(ticket: Ticket) {
        val waiting = triggersOf(ticket, ticket.undelivered)
        val left = untaken(ticket, ticket.undelivered)
        ticket.undelivered.clear()
        repo.tickets.save(ticket)
        letGo(ticket.id, waiting, left)
    }
    fun restart(ticket: Ticket, running: Assignment, reason: String, note: String) {
        endAssignment(ticket, running, reason)
        requeueUntaken(ticket, running)
        val assignment = newAssignment(ticket)
        val at = now()
        val input = TicketInput(key("input", ticket.id, "restart", assignment.id), "text", at, text = note)
        ticket.inputs.add(input); ticket.undelivered.add(input.id); ticket.updatedAt = at
        repo.tickets.save(ticket)
        options.executor.start(ticket, assignment)
    }
    private fun requeueUntaken(ticket: Ticket, replaced: Assignment) {
        val untaken = ticket.inputs.filter { it.kind == "trigger" && it.readRecorded && it.readAt == null &&
            it.deliveredTo == replaced.id && it.id !in ticket.undelivered }.map { it.id }
        ticket.undelivered.addAll(0, untaken)
    }
    fun end(ticketId: String, by: String, outcome: String, at: String = now(), reason: String? = null) {
        val ticket = requireTicket(ticketId)
        if (!liveTicket(ticket)) return
        val stopping = ticket.assignments.filter { it.state != "ended" }
        val why = reason?.takeIf { it.isNotEmpty() && it != outcome }
        val until = readUntil(ticket)
        val waiting = triggersOf(ticket, ticket.undelivered)
        val left = untaken(ticket, ticket.inputs.filter { it.kind == "trigger" &&
            (!readBefore(it, until) || it.id in ticket.undelivered) }.map { it.id })
        ticket.ended = TicketEnd(at, by, outcome, why); ticket.undelivered.clear(); ticket.updatedAt = now()
        ticket.attention = null; ticket.delivery = null
        for (assignment in stopping) { assignment.state = "ended"; assignment.endedAt = at }
        repo.tickets.save(ticket)
        letGo(ticketId, waiting, left)
        emit("ticket.ended", buildMap {
            put("ticketId", ticketId); put("by", by); put("outcome", outcome); if (why != null) put("reason", why)
        })
        for (assignment in stopping) options.executor.stop(ticket, assignment, reason ?: outcome)
    }
    private fun unfinished(ticket: Ticket, at: String): Boolean {
        val until = readUntil(ticket, false)
        val taken = triggersOf(ticket, ticket.inputs.filter { it.kind == "trigger" && !readBefore(it, until) }.map { it.id })
            .any { ticket.id in owners(it) && takenUp(ticket, it) }
        val latest = latestAssignment(ticket)
        if (taken || !laterThan(latest?.createdAt, at)) return taken
        val report = latest?.report
        val later = ticket.inputs.any { it.kind != "policy-changed" && laterThan(it.at, report?.at) }
        return report?.state != "ready" || ticket.undelivered.isNotEmpty() || later
    }
    private fun newAssignment(ticket: Ticket): Assignment {
        val assignment = Assignment(key("assignment", ticket.id, ticket.assignments.size.toString()), "pending", now())
        ticket.assignments.add(assignment); ticket.delivery = null
        return assignment
    }
    private fun endAssignment(ticket: Ticket, assignment: Assignment, reason: String) {
        assignment.state = "ended"; assignment.endedAt = now(); assignment.endedReason = reason
        emit("assignment.ended", mapOf("ticketId" to ticket.id, "assignmentId" to assignment.id, "reason" to reason))
    }
    fun note(ticketId: String, text: String): Ticket {
        val ticket = requireTicket(ticketId)
        if (!liveTicket(ticket)) throw UserError("ticketEnded")
        val at = now()
        addInput(ticket, TicketInput(key("input", ticketId, "note", at, text), "note", at, text = text))
        return requireTicket(ticketId)
    }
    fun followForContext(ticketId: String, ref: ThreadRef): Boolean {
        if (!liveTicket(requireTicket(ticketId))) throw UserError("ticketEnded")
        if (ticketId in thread(ref).subscriptions) return false
        subscribe(ticketId, ref)
        val thread = thread(ref)
        thread.context = (thread.context.orEmpty() + ticketId).toMutableList()
        repo.threads.save(thread)
        return true
    }
    private fun subscribe(ticketId: String, ref: ThreadRef) {
        val thread = thread(ref)
        if (ticketId !in thread.subscriptions) {
            thread.subscriptions.add(ticketId)
            emit("thread.subscribed", mapOf("threadKey" to thread.key, "ticketId" to ticketId))
        }
        if (thread.context?.contains(ticketId) == true) thread.context = thread.context!!.filter { it != ticketId }.toMutableList()
        repo.threads.save(thread)
    }
}
