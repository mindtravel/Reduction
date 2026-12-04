/* Kotlin port of pinned SuperAgent src/core/ports.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

data class GateResult(val admissible: Boolean, val strength: String? = null,
                      val basis: NativeData? = null, val reason: String? = null)
data class ScopeResult(val listened: Boolean, val observed: Boolean = false,
                       val row: String? = null, val reason: String? = null)
fun interface SourceScope { fun scope(source: String, meta: NativeData): ScopeResult }
interface Policy {
    val version: String
    val paused: Boolean
    val evalTimeoutMs: Long
    fun gate(trigger: Trigger, thread: Thread, tickets: List<Ticket>): GateResult
    fun revalidate(mandate: Mandate): Boolean
    fun admitsInferred(rules: List<String>): Boolean
}
data class Candidate(val evalId: String, val thread: Thread, val triggers: List<Trigger>, val strength: String,
                     val policyVersion: String, val tickets: List<Ticket>) : CoreRecord {
    override fun toJson() = json("evalId" to evalId, "thread" to thread, "triggers" to triggers,
        "strength" to strength, "policyVersion" to policyVersion, "tickets" to tickets)
}
sealed interface AssessmentReason {
    data class Words(val text: String) : AssessmentReason
    data class Structured(val reason: Reason) : AssessmentReason
}
fun AssessmentReason.record(): Reason = when (this) {
    is AssessmentReason.Words -> said(text)
    is AssessmentReason.Structured -> reason
}
/** Each variant matches the upstream union; evalId is the Engine Outcome extension. */
sealed interface Outcome {
    val reason: AssessmentReason
    val audit: NativeData?
    val evalId: String?
    data class Accept(val title: String, val scope: String, override val reason: AssessmentReason,
        val acknowledgement: String? = null, val rules: List<String>? = null, override val audit: NativeData? = null,
        val name: String? = null, val note: String? = null, override val evalId: String? = null) : Outcome
    data class Ignore(override val reason: AssessmentReason, override val audit: NativeData? = null,
        override val evalId: String? = null) : Outcome
    data class Unavailable(override val reason: AssessmentReason, override val audit: NativeData? = null,
        override val evalId: String? = null) : Outcome
    data class Stop(val ticketId: String, override val reason: AssessmentReason, override val audit: NativeData? = null,
        override val evalId: String? = null) : Outcome
}
interface Assessor {
    /** Queue only, idempotently per evalId. */
    fun request(candidate: Candidate)
    fun release(evalId: String) {}
}
interface Executor {
    /** These methods queue work inside Engine transactions; hosts perform it after commit. */
    fun start(ticket: Ticket, assignment: Assignment)
    fun deliver(ticket: Ticket, assignment: Assignment)
    fun stop(ticket: Ticket, assignment: Assignment, reason: String)
}
data class OutboundMessage(val id: String, val channel: ChannelRef, val text: String, val kind: String,
                           val ticketId: String? = null) : CoreRecord {
    override fun toJson() = json("id" to id, "channel" to channel, "text" to text, "kind" to kind, "ticketId" to ticketId)
}
interface Outbox {
    fun send(message: OutboundMessage)
    fun status(id: String): String?
    fun withdraw(id: String)
}
data class DomainEvent(val type: String, val at: String, val data: NativeData)
interface TriggerRepository {
    fun get(id: String): Trigger?
    fun save(trigger: Trigger)
    fun disposition(id: String): TriggerDisposition?
    fun saveDisposition(id: String, value: TriggerDisposition)
}
interface ThreadRepository {
    fun get(key: String): Thread?
    fun save(thread: Thread)
    fun list(): List<Thread>
    fun active(): List<Thread>
}
interface TicketRepository {
    fun get(id: String): Ticket?
    fun save(ticket: Ticket)
    fun list(): List<Ticket>
    fun open(): List<Ticket>
    fun active(): List<Ticket>
}
interface DecisionRepository {
    fun get(id: String): Decision?
    fun save(decision: Decision)
    fun byThread(key: String): List<Decision>
}
interface Repositories {
    fun <T> atomic(work: () -> T): T
    val triggers: TriggerRepository
    val threads: ThreadRepository
    val tickets: TicketRepository
    val decisions: DecisionRepository
}
