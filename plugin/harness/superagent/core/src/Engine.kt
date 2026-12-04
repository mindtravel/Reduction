/* Kotlin port of pinned SuperAgent src/core/engine.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

/** Synchronous, serialized domain commands. Ports queue external work inside the transaction. */
class Engine(private val options: EngineOptions) :
    EngineForSources, EngineForMainSession, EngineForPeople, EngineForExecutor, EngineForSettings {
    private val repo = options.repo
    private val replies = Replies(options)
    private val tickets = Tickets(options, replies)
    private val assignments = Assignments(options, tickets, replies)
    private val evals = Evals(options, tickets)
    private val intake = Intake(options, tickets)

    @Synchronized override fun receive(trigger: Trigger): String = repo.atomic { intake.receive(trigger) }
    @Synchronized override fun bindThread(ticketId: String, thread: ThreadRef, own: Boolean): Ticket =
        repo.atomic { tickets.bind(ticketId, thread, own) }
    @Synchronized override fun threadClosed(thread: ThreadRef, outcome: String, at: String) {
        repo.atomic { tickets.threadClosed(thread, outcome, isoTime(at)) }
    }
    @Synchronized fun evaluateDue() {
        val policy = options.policy()
        for (thread in repo.threads.active()) if (thread.evaluating != null) repo.atomic { evals.due(thread, policy) }
        if (policy.paused) return
        for (ticket in repo.tickets.active())
            if (!liveTicket(ticket) && ticket.undelivered.isNotEmpty()) repo.atomic { tickets.wake(ticket.id) }
        for (thread in repo.threads.active())
            if (thread.pending.isNotEmpty() && thread.evaluating == null) repo.atomic { evals.start(thread.key, policy) }
    }
    @Synchronized override fun candidate(triggerId: String): Candidate? = evals.candidate(triggerId)
    @Synchronized override fun decide(triggerId: String, outcome: Outcome): Decision = repo.atomic { evals.decide(triggerId, outcome) }
    @Synchronized override fun attach(ticketId: String, triggerId: String, note: String?): Ticket = repo.atomic {
        if (repo.triggers.disposition(triggerId)?.handbacks?.any { it.ticketId == ticketId } == true) throw UserError("handedBackHere")
        val trigger = tickets.attachable(ticketId, triggerId)
        evals.withdraw(trigger)
        tickets.attach(ticketId, trigger, note)
        evals.routed(triggerId, ticketId)
        tickets.wake(ticketId)
        requireNotNull(repo.tickets.get(ticketId))
    }
    @Synchronized override fun requestStatus(ticketId: String): Boolean = repo.atomic { tickets.requestStatus(ticketId) }
    @Synchronized override fun reply(request: ReplyRequest): Reply = repo.atomic { replies.reply(request) }
    @Synchronized override fun candidateDelivered(evalId: String) { repo.atomic { evals.delivered(evalId, options.policy()) } }
    @Synchronized override fun reevaluate(triggerId: String): Boolean = repo.atomic { evals.reevaluate(triggerId) }
    @Synchronized override fun dismiss(decisionId: String): Decision = repo.atomic { evals.dismiss(decisionId) }
    @Synchronized override fun unsubscribe(thread: String): Boolean = repo.atomic { tickets.dropSubscriptions(thread, "person") }
    @Synchronized override fun stopTicket(ticketId: String, reason: String?): Ticket = repo.atomic { tickets.stop(ticketId, reason) }
    @Synchronized override fun retryTicket(ticketId: String): Ticket = repo.atomic { tickets.retry(ticketId) }
    @Synchronized override fun assignmentStarted(ticketId: String, assignmentId: String) { repo.atomic { assignments.started(ticketId, assignmentId) } }
    @Synchronized override fun inputsDelivered(ticketId: String, assignmentId: String, inputIds: List<String>) {
        repo.atomic { assignments.delivered(ticketId, assignmentId, inputIds) }
    }
    @Synchronized override fun inputsRead(ticketId: String, inputIds: List<String>) { repo.atomic { assignments.read(ticketId, inputIds) } }
    @Synchronized override fun turnEnded(ticketId: String, assignmentId: String) { repo.atomic { assignments.turnEnded(ticketId, assignmentId) } }
    @Synchronized override fun deliveryFailed(ticketId: String, assignmentId: String, error: String) {
        repo.atomic { assignments.deliveryFailed(ticketId, assignmentId, error) }
    }
    @Synchronized override fun markUnrelated(ticketId: String, thread: String, reason: String) {
        repo.atomic { tickets.markUnrelated(ticketId, thread, reason) }
    }
    @Synchronized override fun followForContext(ticketId: String, thread: ThreadRef): Boolean =
        repo.atomic { tickets.followForContext(ticketId, thread) }
    @Synchronized override fun note(ticketId: String, text: String): Ticket = repo.atomic { tickets.note(ticketId, text) }
    @Synchronized override fun handback(ticketId: String, triggerId: String, reason: String): Boolean =
        repo.atomic { evals.handback(ticketId, triggerId, reason) }
    @Synchronized override fun report(ticketId: String, report: WorkerReport): Ticket = repo.atomic { assignments.report(ticketId, report) }
    @Synchronized override fun assignmentInterrupted(ticketId: String, assignmentId: String) {
        repo.atomic { assignments.interrupted(ticketId, assignmentId) }
    }
    @Synchronized override fun policyChanged(from: String, to: String, effects: Map<String, NativeData>) {
        repo.atomic { tickets.policyChanged(from, to, effects); evals.policyChanged(from, to) }
    }
}

interface EngineForSources {
    fun receive(trigger: Trigger): String
    fun bindThread(ticketId: String, thread: ThreadRef, own: Boolean): Ticket
    fun threadClosed(thread: ThreadRef, outcome: String, at: String)
}
interface EngineForMainSession {
    fun candidate(triggerId: String): Candidate?
    fun candidateDelivered(evalId: String)
    fun decide(triggerId: String, outcome: Outcome): Decision
    fun attach(ticketId: String, triggerId: String, note: String? = null): Ticket
    fun reply(request: ReplyRequest): Reply
    fun requestStatus(ticketId: String): Boolean
    fun note(ticketId: String, text: String): Ticket
}
interface EngineForPeople {
    fun stopTicket(ticketId: String, reason: String? = null): Ticket
    fun retryTicket(ticketId: String): Ticket
    fun reevaluate(triggerId: String): Boolean
    fun unsubscribe(thread: String): Boolean
    fun dismiss(decisionId: String): Decision
}
interface EngineForSettings { fun policyChanged(from: String, to: String, effects: Map<String, NativeData> = emptyMap()) }
interface EngineForExecutor {
    fun assignmentStarted(ticketId: String, assignmentId: String)
    fun inputsDelivered(ticketId: String, assignmentId: String, inputIds: List<String>)
    fun inputsRead(ticketId: String, inputIds: List<String>)
    fun turnEnded(ticketId: String, assignmentId: String)
    fun deliveryFailed(ticketId: String, assignmentId: String, error: String)
    fun assignmentInterrupted(ticketId: String, assignmentId: String)
    fun report(ticketId: String, report: WorkerReport): Ticket
    fun markUnrelated(ticketId: String, thread: String, reason: String)
    fun handback(ticketId: String, triggerId: String, reason: String): Boolean
    fun followForContext(ticketId: String, thread: ThreadRef): Boolean
    fun reply(request: ReplyRequest): Reply
}
