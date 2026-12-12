/* Kotlin port of pinned SuperAgent src/core/replies.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

data class ReplyRequest(val purpose: String, val text: String, val ticketId: String? = null,
                        val triggerId: String? = null, val question: String? = null)
data class Reply(val id: String, val status: String, val reused: Boolean) : CoreRecord {
    override fun toJson() = json("id" to id, "status" to status, "reused" to reused)
}

internal class Replies(options: EngineOptions) : EnginePart(options) {
    fun reply(request: ReplyRequest): Reply = if (request.purpose == "acknowledgement") acknowledge(request) else answer(request)

    fun acknowledgeAccepted(ticketId: String, trigger: Trigger, text: String) {
        val channel = trigger.channel
        if (channel != null && trigger.human)
            options.outbox.send(OutboundMessage(key("ack", trigger.id), channel, text, "acknowledgement", ticketId))
    }
    fun withdrawAttention(attentionId: String) { options.outbox.withdraw(key("attention-reply", attentionId)) }
    private fun acknowledge(request: ReplyRequest): Reply {
        val ticket = requireTicket(requireNotNull(request.ticketId))
        if (!liveTicket(ticket)) throw UserError("ackEnded")
        val trigger = request.triggerId?.let(repo.triggers::get) ?: throw UserError("unknownTrigger")
        if (!reaches(ticket, trigger, false)) throw UserError("notReached")
        val channel = trigger.channel ?: throw UserError("ackNoChannel")
        val id = key("ack", trigger.id)
        val existing = options.outbox.status(id)
        if (existing == null && !trigger.human) throw UserError("ackNotPerson")
        if (existing == null) options.outbox.send(OutboundMessage(id, channel, request.text, "acknowledgement", ticket.id))
        takeUp(ticket.id, trigger.id)
        return Reply(id, options.outbox.status(id) ?: "pending", existing != null)
    }
    private fun answer(request: ReplyRequest): Reply {
        val trigger = request.triggerId?.takeIf { it.isNotEmpty() }?.let(repo.triggers::get)
        if (!request.triggerId.isNullOrEmpty() && trigger == null) throw UserError("unknownTrigger")
        val ticket = request.ticketId?.takeIf { it.isNotEmpty() }?.let(::requireTicket)
            ?: trigger?.let { input -> repo.tickets.list().firstOrNull { reaches(it, input) } }
        if (request.purpose == "result") {
            val outcome = ticket?.let(::ticketOutcome)
            val reported = ticket != null && liveTicket(ticket) && latestAssignment(ticket)?.report?.state == "ready"
            if (ticket == null || !(outcome in listOf("merged", "completed", "dropped") || reported)) throw UserError("notReady")
        }
        val attention = if (request.purpose == "attention") ticket?.attention else null
        if (request.purpose == "attention" && (attention == null || attention.question != request.question)) throw UserError("notAttention")
        if (request.purpose == "answer" && trigger?.human != true) throw UserError("notQuestion")
        val id = attention?.let { key("attention-reply", it.id) } ?: key("reply", trigger?.id ?: ticket?.id ?: "", request.text)
        val existing = options.outbox.status(id)
        val ready = ticket == null || trigger == null || ticket.answers?.contains(trigger.id) == true
        if (request.purpose == "answer" && !ready && existing == null) throw UserError("noAnswer")
        val asker = attention?.triggerId?.takeIf { it.isNotEmpty() }?.let(repo.triggers::get)
        val channel = if (request.purpose == "answer") trigger?.channel else asker?.channel ?: ticket?.let(::sourceChannel)
        if (channel == null) throw UserError("noChannel")
        options.outbox.send(OutboundMessage(id, channel, request.text, "reply", ticket?.id))
        if (request.purpose == "answer" && ticket != null && trigger != null && ticket.answers?.contains(trigger.id) == true) {
            ticket.answers = ticket.answers!!.filter { it != trigger.id }.toMutableList()
            repo.tickets.save(ticket)
        }
        return Reply(id, options.outbox.status(id) ?: "pending", existing != null)
    }
    private fun sourceChannel(ticket: Ticket) = source(ticket)?.channel ?: ticket.channels.firstOrNull()
}
