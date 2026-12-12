/* Kotlin port of pinned SuperAgent src/core/evals.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

import java.time.Instant

internal val Outcome.kind: String get() = when (this) {
    is Outcome.Accept -> "accept"
    is Outcome.Ignore -> "ignore"
    is Outcome.Unavailable -> "unavailable"
    is Outcome.Stop -> "stop"
}
private data class Finished(val kind: String, val reason: List<Reason>, val audit: NativeData? = null,
    val ticketId: String? = null, val mandate: Mandate? = null)
private fun stronger(a: String, b: String) = if (a == "explicit" || b == "explicit") "explicit" else "inferred"
private fun timePlus(value: String, ms: Long) = instantTime(Instant.parse(value).plusMillis(ms))

internal class Evals(options: EngineOptions, private val tickets: Tickets) : EnginePart(options) {
    fun due(thread: Thread, policy: Policy) {
        val evaluation = thread.evaluating ?: return
        if (policy.paused && !evaluation.pausedAt.isNullOrEmpty()) return
        val now = now()
        if (policy.paused) evaluation.pausedAt = now
        else if (!evaluation.pausedAt.isNullOrEmpty()) {
            evaluation.deadline = timePlus(evaluation.deadline,
                Instant.parse(now).toEpochMilli() - Instant.parse(evaluation.pausedAt).toEpochMilli())
            evaluation.pausedAt = null
        } else if (!evaluation.delivered.isNullOrEmpty() && evaluation.deadline <= now) {
            expire(thread); return
        } else return
        repo.threads.save(thread)
    }
    fun delivered(evalId: String, policy: Policy) {
        val thread = repo.threads.active().find { it.evaluating?.id == evalId } ?: return
        val evaluation = thread.evaluating ?: return
        if (!evaluation.delivered.isNullOrEmpty()) return
        val now = now()
        evaluation.delivered = now
        evaluation.deadline = timePlus(now, policy.evalTimeoutMs)
        repo.threads.save(thread)
    }
    private fun expire(thread: Thread) {
        val expired = (thread.expired ?: 0) + 1
        if (expired > 2) {
            finish(thread, thread.evaluating!!, Finished("unavailable", listOf(Reason("timeout")))); return
        }
        val evaluation = thread.evaluating!!
        thread.evaluating = null; thread.expired = expired
        thread.pending = (evaluation.triggerIds + thread.pending.filter { it !in evaluation.triggerIds }).toMutableList()
        repo.threads.save(thread)
        options.assessor.release(evaluation.id)
    }
    fun start(threadKeyValue: String, policy: Policy) {
        val thread = requireNotNull(repo.threads.get(threadKeyValue))
        val at = now()
        fun delivered(id: String) = repo.triggers.get(id)?.let { owners(it).isNotEmpty() } == true
        if (thread.pending.any(::delivered)) {
            val followups = thread.pending.filter(::delivered)
            thread.pending = thread.pending.filter { it !in followups }.toMutableList()
            repo.threads.save(thread)
            for (triggerId in followups) emit("trigger.followup", mapOf("triggerId" to triggerId))
            if (thread.pending.isEmpty()) return
        }
        val accepted = accepted(thread.key)
        val started = thread.pending.filter { it in accepted }
        if (started.isNotEmpty()) ignore(thread, started,
            started.map { Reason("startedTicket", mapOf("ticket" to accepted.getValue(it).ticketId!!), it) }, policy, at)
        val triggers = thread.pending.mapNotNull(repo.triggers::get)
        val onThread = ticketsOnThread(thread)
        val reasons = mutableListOf<Reason>()
        var strongest: Pair<Trigger, GateResult>? = null
        for (trigger in triggers) {
            val gate = policy.gate(trigger, thread, onThread)
            if (!gate.admissible) { reasons.add(Reason(requireNotNull(gate.reason), triggerId = trigger.id)); continue }
            val current = strongest
            val later = gate.strength == current?.second?.strength && current != null && trigger.at >= current.first.at
            val weaker = current == null || stronger(current.second.strength!!, gate.strength!!) != current.second.strength
            if (weaker || later) strongest = trigger to gate
        }
        val chosen = strongest
        if (chosen == null) {
            if (thread.pending.isNotEmpty()) ignore(thread, thread.pending.toList(),
                reasons.ifEmpty { listOf(Reason("noAdmissible")) }, policy, at)
            repo.threads.save(thread)
            return
        }
        val evalId = key("eval", thread.key, policy.version, at, *thread.pending.toTypedArray())
        val strength = chosen.second.strength!!
        thread.evaluating = Evaluation(evalId, thread.key, thread.pending.toList(), strength, chosen.first.actor,
            chosen.second.basis!!, policy.version, at, timePlus(at, policy.evalTimeoutMs), primary = chosen.first.id)
        thread.pending.clear()
        repo.threads.save(thread)
        for (trigger in triggers) {
            val disposition = repo.triggers.disposition(trigger.id) ?: TriggerDisposition(mutableListOf(), at)
            disposition.evalId = evalId
            repo.triggers.saveDisposition(trigger.id, disposition)
        }
        emit("eval.started", mapOf("evalId" to evalId, "threadKey" to thread.key,
            "triggerIds" to thread.evaluating!!.triggerIds, "strength" to strength))
        options.assessor.request(candidateOf(thread))
    }
    fun candidate(triggerId: String): Candidate? = holding(triggerId)?.let(::candidateOf)
    fun decide(triggerId: String, outcome: Outcome): Decision {
        val trigger = repo.triggers.get(triggerId) ?: throw UserError("unknownTrigger")
        val held = holding(triggerId)
        if (!outcome.evalId.isNullOrEmpty() && held?.evaluating?.id != outcome.evalId)
            throw UserError("evalFinished", mapOf("eval" to outcome.evalId!!))
        val earlier = if (outcome is Outcome.Accept) accepted(threadKey(trigger.threads.first()))[triggerId] else null
        if (earlier != null) {
            val others = held?.evaluating?.triggerIds.orEmpty().filter { it != triggerId }
            if (held != null && others.isNotEmpty()) reassess(held, Reason("acceptedBefore", mapOf("trigger" to triggerId)), listOf(triggerId))
            else if (held != null) finish(held, held.evaluating!!,
                Finished("ignore", listOf(Reason("startedTicket", mapOf("ticket" to earlier.ticketId!!), triggerId))))
            return earlier
        }
        if (outcome !is Outcome.Stop) leftToWorkers(trigger)
        val thread = held ?: thread(trigger.threads.first())
        val evaluation = held?.evaluating ?: directEval(thread, trigger, outcome.kind, (outcome as? Outcome.Stop)?.ticketId)
        if (outcome is Outcome.Accept && evaluation.strength != "explicit" && !policy().admitsInferred(outcome.rules.orEmpty()))
            throw UserError("notExplicit")
        return decideEval(thread, evaluation, outcome)
    }
    fun reevaluate(triggerId: String): Boolean {
        if (!requeue(triggerId)) return false
        emit("trigger.requeued", mapOf("triggerId" to triggerId))
        return true
    }
    private fun requeue(triggerId: String): Boolean {
        val trigger = repo.triggers.get(triggerId) ?: throw UserError("unknownTrigger")
        if (holding(triggerId) != null) return false
        queueForEval(trigger)
        val disposition = repo.triggers.disposition(triggerId) ?: TriggerDisposition(mutableListOf(), now())
        disposition.requeued = true
        repo.triggers.saveDisposition(triggerId, disposition)
        return true
    }
    fun handback(ticketId: String, triggerId: String, reason: String): Boolean {
        val ticket = requireTicket(ticketId)
        if (ticket.inputs.none { it.kind == "trigger" && it.triggerId == triggerId }) throw UserError("notReached")
        if (repo.triggers.disposition(triggerId)?.handbacks?.any { it.ticketId == ticketId } == true) throw UserError("handedBack")
        return handBack(ticketId, requireNotNull(repo.triggers.get(triggerId)), reason)
    }
    fun dismiss(decisionId: String): Decision {
        val decision = repo.decisions.get(decisionId)
        if (decision?.kind != "unavailable") throw UserError("unknownProblem")
        decision.dismissed = true
        repo.decisions.save(decision)
        return decision
    }
    fun withdraw(trigger: Trigger) {
        val thread = repo.threads.get(threadKey(trigger.threads.first())) ?: return
        if (trigger.id !in thread.pending) return
        thread.pending = thread.pending.filter { it != trigger.id }.toMutableList()
        repo.threads.save(thread)
    }
    fun routed(triggerId: String, ticketId: String) {
        val held = holding(triggerId)
        val reason = Reason("routed", mapOf("ticket" to ticketId))
        if (held?.evaluating?.triggerIds?.size == 1) finish(held, held.evaluating!!, Finished("ignore", listOf(reason)))
        else if (held != null) reassess(held, reason.copy(triggerId = triggerId), listOf(triggerId))
    }
    fun policyChanged(from: String, to: String) {
        for (thread in repo.threads.active()) if (thread.evaluating != null) reassess(thread, Reason("policyChanged"))
        emit("policy.changed", mapOf("from" to from, "to" to to))
    }
    private fun reassess(thread: Thread, reason: Reason, without: List<String> = emptyList()): Decision {
        val ids = thread.evaluating!!.triggerIds.filter { it !in without }
        val decision = finish(thread, thread.evaluating!!, Finished("unavailable", listOf(reason)))
        val current = requireNotNull(repo.threads.get(thread.key))
        current.pending = (ids + current.pending.filter { it !in ids }).toMutableList()
        repo.threads.save(current)
        return decision
    }
    private fun holding(triggerId: String): Thread? {
        val trigger = repo.triggers.get(triggerId) ?: return null
        return repo.threads.get(threadKey(trigger.threads.first()))?.takeIf { it.evaluating?.triggerIds?.contains(triggerId) == true }
    }
    private fun candidateOf(thread: Thread): Candidate {
        val evaluation = thread.evaluating!!
        return Candidate(evaluation.id, thread, evaluation.triggerIds.mapNotNull(repo.triggers::get),
            evaluation.strength, evaluation.policyVersion, ticketsOnThread(thread))
    }
    private fun ignore(thread: Thread, ids: List<String>, reason: List<Reason>, policy: Policy, at: String) {
        val evaluation = Evaluation(key("eval", thread.key, "ignored", policy.version, at, *ids.toTypedArray()),
            thread.key, ids, "inferred", ActorRef(thread.ref.source, ""), mapOf("via" to "followup"), policy.version, at, at)
        record(thread, evaluation, Finished("ignore", reason))
        thread.pending = thread.pending.filter { it !in ids }.toMutableList()
        thread.expired = null
    }
    private fun accepted(threadKey: String): Map<String, Decision> {
        val accepted = linkedMapOf<String, Decision>()
        for (decision in repo.decisions.byThread(threadKey)) {
            if (decision.kind != "accept" || decision.ticketId.isNullOrEmpty()) continue
            for (id in decision.triggerIds) accepted.putIfAbsent(id, decision)
        }
        return accepted
    }
    private fun directEval(thread: Thread, trigger: Trigger, kind: String, ticketId: String?): Evaluation {
        val policy = policy()
        val gate = policy.gate(trigger, thread, ticketsOnThread(thread))
        if (!gate.admissible) throw UserError("notAdmissible", mapOf("reason" to requireNotNull(gate.reason)))
        val at = now()
        if (trigger.id in thread.pending) {
            thread.pending = thread.pending.filter { it != trigger.id }.toMutableList()
            repo.threads.save(thread)
        }
        val parts = listOf("eval", thread.key, "direct", trigger.id, kind) +
            listOfNotNull(ticketId?.takeIf { it.isNotEmpty() }) + at
        return Evaluation(key(*parts.toTypedArray()), thread.key, listOf(trigger.id), gate.strength!!, trigger.actor,
            gate.basis!!, policy.version, at, at, primary = trigger.id)
    }
    private fun decideEval(thread: Thread, evaluation: Evaluation, outcome: Outcome): Decision {
        if (policy().version != evaluation.policyVersion) {
            if (thread.evaluating?.id == evaluation.id) return reassess(thread, Reason("policyChanged"))
            return finish(thread, evaluation, Finished("unavailable", listOf(Reason("policyChanged")), outcome.audit))
        }
        val reason = listOf(outcome.reason.record())
        if (outcome is Outcome.Ignore || outcome is Outcome.Unavailable) {
            val unassessed = if (outcome is Outcome.Ignore && evaluation.strength != "explicit" && outcome.audit == null)
                listOf(Reason("ignoredFromCard")) else emptyList()
            return finish(thread, evaluation, Finished(outcome.kind, unassessed + reason, outcome.audit))
        }
        if (outcome is Outcome.Stop) {
            val ticket = repo.tickets.get(outcome.ticketId)
            if (ticket == null || !liveTicket(ticket)) return finish(thread, evaluation, Finished("ignore", listOf(Reason("stopUnknown")), outcome.audit))
            if (evaluation.strength != "explicit") return finish(thread, evaluation, Finished("ignore", listOf(Reason("stopNotExplicit")), outcome.audit))
            val decision = finish(thread, evaluation, Finished("stop", reason, outcome.audit, ticket.id))
            tickets.end(ticket.id, "human", "stopped", now(), (outcome.reason as? AssessmentReason.Words)?.text)
            return decision
        }
        return accept(thread, evaluation, outcome as Outcome.Accept)
    }
    private fun accept(thread: Thread, evaluation: Evaluation, outcome: Outcome.Accept): Decision {
        val at = now()
        val basis = evaluation.basis + if (outcome.rules != null) mapOf("rules" to outcome.rules) else emptyMap()
        val mandate = Mandate(evaluation.strength, evaluation.policyVersion, basis, evaluation.actor, outcome.scope)
        val ticketId = key("ticket", evaluation.id)
        val decision = finish(thread, evaluation, Finished("accept", listOf(outcome.reason.record()), outcome.audit, ticketId, mandate))
        tickets.create(ticketId, decision.id, mandate, evaluation, outcome, at)
        return decision
    }
    private fun finish(thread: Thread, evaluation: Evaluation, outcome: Finished): Decision {
        val decision = record(thread, evaluation, outcome)
        if (thread.evaluating?.id != evaluation.id) return decision
        thread.evaluating = null; thread.expired = null
        repo.threads.save(thread)
        options.assessor.release(evaluation.id)
        return decision
    }
    private fun record(thread: Thread, evaluation: Evaluation, outcome: Finished): Decision {
        val at = now()
        val decision = Decision(key("decision", evaluation.id), evaluation.id, thread.key, evaluation.triggerIds,
            evaluation.policyVersion, at, outcome.kind, outcome.reason, evaluation.strength,
            outcome.ticketId?.takeIf { it.isNotEmpty() }, outcome.mandate, outcome.audit)
        repo.decisions.save(decision)
        for (id in evaluation.triggerIds) {
            val disposition = repo.triggers.disposition(id) ?: TriggerDisposition(mutableListOf(), at)
            disposition.evalId = evaluation.id; disposition.decisionId = decision.id
            repo.triggers.saveDisposition(id, disposition)
        }
        emit("decision.recorded", mapOf("decisionId" to decision.id, "kind" to decision.kind, "threadKey" to thread.key))
        return decision
    }
}
