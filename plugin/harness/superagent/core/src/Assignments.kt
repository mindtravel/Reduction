/* Kotlin port of pinned SuperAgent src/core/assignments.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

/** questionSpecified preserves the upstream distinction between undefined and null. */
data class WorkerReport(val state: String, val summary: String, val question: String? = null,
    val questionSpecified: Boolean = question != null, val askedBy: String? = null, val answers: String? = null)
private const val RECOVERY_NOTE = "The host restarted during this ticket. Inspect the current worktree, git history and GitHub state before continuing. Do not repeat an already completed external operation. Finish the original assignment and report its status."

internal class Assignments(options: EngineOptions, private val tickets: Tickets, private val replies: Replies) : EnginePart(options) {
    fun started(ticketId: String, assignmentId: String) {
        val ticket = requireTicket(ticketId)
        val assignment = ticket.assignments.find { it.id == assignmentId } ?: return
        if (assignment.state == "ended") return
        assignment.state = "running"
        if (assignment.startedAt == null) assignment.startedAt = now()
        ticket.updatedAt = now()
        repo.tickets.save(ticket)
        if (liveTicket(ticket) && ticket.undelivered.isNotEmpty()) options.executor.deliver(ticket, assignment)
        emit("assignment.started", mapOf("ticketId" to ticketId, "assignmentId" to assignmentId))
    }
    fun delivered(ticketId: String, assignmentId: String, inputIds: List<String>) {
        val ticket = running(ticketId, assignmentId) ?: return
        ticket.undelivered = ticket.undelivered.filter { it !in inputIds }.toMutableList()
        ticket.updatedAt = now()
        runningAssignment(ticket)!!.deliveredAt = ticket.updatedAt
        for (input in ticket.inputs) if (input.kind == "trigger" && input.id in inputIds) {
            input.readRecorded = true
            input.deliveredTo = assignmentId
        }
        ticket.delivery = null
        repo.tickets.save(ticket)
    }
    fun read(ticketId: String, inputIds: List<String>) {
        val ticket = requireTicket(ticketId)
        if (!liveTicket(ticket)) return
        for (input in ticket.inputs) if (input.kind == "trigger" && input.id in inputIds) {
            if (input.readAt.isNullOrEmpty()) input.readAt = now()
            input.readRecorded = true
        }
        repo.tickets.save(ticket)
    }
    fun turnEnded(ticketId: String, assignmentId: String) {
        val ticket = running(ticketId, assignmentId) ?: return
        runningAssignment(ticket)!!.idleAt = now()
        repo.tickets.save(ticket)
    }
    fun deliveryFailed(ticketId: String, assignmentId: String, error: String) {
        val ticket = running(ticketId, assignmentId) ?: return
        ticket.delivery = DeliveryFailure(error.take(300), now())
        repo.tickets.save(ticket)
    }
    fun interrupted(ticketId: String, assignmentId: String) {
        val ticket = running(ticketId, assignmentId) ?: return
        val running = runningAssignment(ticket) ?: return
        val report = running.report
        val busy = !running.deliveredAt.isNullOrEmpty() && report != null && running.deliveredAt!! >= report.at
        val settled = report != null && report.state in listOf("waiting", "ready", "blocked", "failed") && !busy
        if (!settled) tickets.restart(ticket, running, "hostRestarted", RECOVERY_NOTE)
        else if (ticket.undelivered.isNotEmpty()) options.executor.deliver(ticket, running)
    }
    fun report(ticketId: String, report: WorkerReport): Ticket {
        val ticket = requireTicket(ticketId)
        if (!liveTicket(ticket)) throw UserError("ticketEnded")
        if (!report.question.isNullOrEmpty() && (report.state == "ready" || !report.answers.isNullOrEmpty())) throw UserError("questionWithResult")
        if (!report.askedBy.isNullOrEmpty() && report.question.isNullOrEmpty()) throw UserError("askerWithoutQuestion")
        fun person(id: String, channel: Boolean): Boolean {
            val trigger = repo.triggers.get(id)
            return trigger != null && trigger.human && (!channel || trigger.channel != null) && reaches(ticket, trigger, false)
        }
        if (!report.askedBy.isNullOrEmpty() && !person(report.askedBy, true)) throw UserError("notAsker")
        if (!report.answers.isNullOrEmpty() && !person(report.answers, false)) throw UserError("notAnswerable")
        val assignment = runningAssignment(ticket) ?: latestAssignment(ticket) ?: throw UserError("unknownAssignment")
        if (assignment.state == "ended") throw UserError("assignmentEnded")
        val at = now()
        val previous = ticket.attention
        val asked = if (!report.question.isNullOrEmpty() && report.question != previous?.question)
            Attention(key("attention", ticketId, report.question, at), report.question, report.askedBy?.takeIf { it.isNotEmpty() })
            else previous
        val attention = if (report.questionSpecified && report.question == null || report.state == "ready") null else asked
        ticket.attention = attention
        if (previous != null && previous.id != attention?.id) replies.withdrawAttention(previous.id)
        assignment.report = Report(report.state, report.summary, at)
        ticket.updatedAt = at
        if (!report.answers.isNullOrEmpty()) {
            if (ticket.answers?.contains(report.answers) != true) ticket.answers = (ticket.answers.orEmpty() + report.answers).toMutableList()
            takeUp(ticketId, report.answers)
        }
        if (report.state in listOf("blocked", "failed"))
            ticket.undelivered = ticket.undelivered.filter { id -> !automatic(ticket.inputs.find { it.id == id }) }.toMutableList()
        repo.tickets.save(ticket)
        if (report.state == "failed" && isUserHandoff(ticket)) {
            tickets.retryOrFail(ticketId, assignment.id, report.summary)
            return requireTicket(ticketId)
        }
        val ready = if (ticket.follows.isNullOrEmpty()) "completed" else tickets.followsDone(ticket)?.outcome
        val outcome = when (report.state) {
            "dropped" -> tickets.followsDone(ticket)?.outcome ?: "dropped"
            "ready" -> ready
            else -> null
        }
        if (outcome != null) tickets.end(ticketId, "executor", outcome, at)
        return requireTicket(ticketId)
    }
    private fun running(ticketId: String, assignmentId: String): Ticket? {
        val ticket = requireTicket(ticketId)
        return ticket.takeIf { liveTicket(it) && runningAssignment(it)?.id == assignmentId }
    }
    private fun isUserHandoff(ticket: Ticket): Boolean {
        val trigger = source(ticket) ?: return false
        return trigger.source == "assistant" && trigger.human && trigger.addressed == "direct" && trigger.channel != null &&
            (trigger.meta["workspaceId"] as? String)?.isNotEmpty() == true &&
            (trigger.meta["workspaceBinding"] as? String)?.isNotEmpty() == true
    }
}
