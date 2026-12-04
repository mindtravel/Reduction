/*
 * Kotlin port of deepseek-ai/dsh-superagent-prototype, commit
 * 8c32a9dc5d72c033816c6a8110b37f40cf94fba4 (src/core/model.ts, stage.ts, ids.ts).
 * Copyright (c) 2026 DeepSeek Harness Team. MIT; see resources/META-INF/licenses/dsh-superagent-prototype.txt.
 */
package com.mindtravel.reduction.plugin.harness.superagent.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatterBuilder

typealias NativeData = Map<String, Any?>

/** Values entering the core are source facts; text/meta never grant authority. */
interface CoreRecord { fun toJson(): JSONObject }

internal fun json(vararg fields: Pair<String, Any?>): JSONObject = JSONObject().also { result ->
    fields.forEach { (key, value) -> if (value != null) result.put(key, jsonValue(value)) }
}
internal fun jsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is CoreRecord -> value.toJson()
    is Map<*, *> -> JSONObject().also { out -> value.forEach { (k, v) -> out.put(k.toString(), jsonValue(v)) } }
    is Iterable<*> -> JSONArray().also { out -> value.forEach { out.put(jsonValue(it)) } }
    else -> value
}
internal fun JSONObject.stringOrNull(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
internal fun JSONObject.boolOrNull(key: String): Boolean? = if (!has(key) || isNull(key)) null else getBoolean(key)
internal fun JSONObject.strings(key: String): MutableList<String> =
    optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) }.toMutableList() } ?: mutableListOf()
internal fun <T> JSONObject.records(key: String, read: (JSONObject) -> T): MutableList<T> =
    optJSONArray(key)?.let { a -> (0 until a.length()).map { read(a.getJSONObject(it)) }.toMutableList() } ?: mutableListOf()
/** Use only the JSON API shared by Android and the JVM implementation. */
internal fun jsonData(value: JSONObject): NativeData = value.keys().asSequence().associateWith { key ->
    fun native(item: Any?): Any? = when (item) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonData(item)
        is JSONArray -> (0 until item.length()).map { native(item.get(it)) }
        else -> item
    }
    native(value.get(key))
}
internal fun JSONObject.data(key: String): NativeData = optJSONObject(key)?.let(::jsonData) ?: emptyMap()
/** Native codec equivalent of JSON.stringify; not an additional domain command or authority boundary. */
fun jsonText(value: Any?): String =
    wellFormedJson(JSONArray().put(jsonValue(value)).toString().let { it.substring(1, it.length - 1) })

/** JSON.stringify preserves lone UTF-16 units as escapes before the UTF-8 storage/transport boundary. */
fun wellFormedJson(encoded:String):String = buildString {
    var index=0
    while(index<encoded.length) {
        val char=encoded[index]
        if(char.isHighSurrogate() && index+1<encoded.length && encoded[index+1].isLowSurrogate()) {
            append(char);append(encoded[++index])
        } else if(char.isSurrogate())append("\\u").append(char.code.toString(16).padStart(4,'0'))
        else append(char)
        index++
    }
}

data class ActorRef(val source: String, val id: String) : CoreRecord {
    override fun toJson() = json("source" to source, "id" to id)
    companion object { fun fromJson(j: JSONObject) = ActorRef(j.getString("source"), j.getString("id")) }
}
data class ThreadRef(val source: String, val id: String) : CoreRecord {
    override fun toJson() = json("source" to source, "id" to id)
    companion object { fun fromJson(j: JSONObject) = ThreadRef(j.getString("source"), j.getString("id")) }
}
data class ChannelRef(val source: String, val thread: String, val address: Map<String, String>) : CoreRecord {
    override fun toJson() = json("source" to source, "thread" to thread, "address" to address)
    companion object { fun fromJson(j: JSONObject) = ChannelRef(j.getString("source"), j.getString("thread"),
        j.getJSONObject("address").let { a -> a.keys().asSequence().associateWith { a.getString(it) } }) }
}
data class Trigger(
    val id: String, val source: String, val threads: List<ThreadRef>, val actor: ActorRef,
    val human: Boolean, val at: String, val text: String, val meta: NativeData,
    val addressed: String? = null, val channel: ChannelRef? = null, val url: String? = null
) : CoreRecord {
    override fun toJson() = json("id" to id, "source" to source, "threads" to threads, "actor" to actor,
        "human" to human, "at" to at, "text" to text, "meta" to meta, "addressed" to addressed,
        "channel" to channel, "url" to url)
    companion object { fun fromJson(j: JSONObject) = Trigger(j.getString("id"), j.getString("source"),
        j.records("threads", ThreadRef::fromJson), ActorRef.fromJson(j.getJSONObject("actor")),
        j.getBoolean("human"), j.getString("at"), j.getString("text"), j.data("meta"),
        j.stringOrNull("addressed"), j.optJSONObject("channel")?.let(ChannelRef::fromJson), j.stringOrNull("url")) }
}
data class Reason(val code: String, val values: Map<String, String>? = null, val triggerId: String? = null) : CoreRecord {
    override fun toJson() = json("code" to code, "values" to values, "triggerId" to triggerId)
    companion object { fun fromJson(j: JSONObject) = Reason(j.getString("code"),
        j.optJSONObject("values")?.let { a -> a.keys().asSequence().associateWith { a.getString(it) } }, j.stringOrNull("triggerId")) }
}
data class Handback(val ticketId: String, val reason: String, val at: String) : CoreRecord {
    override fun toJson() = json("ticketId" to ticketId, "reason" to reason, "at" to at)
    companion object { fun fromJson(j: JSONObject) = Handback(j.getString("ticketId"), j.getString("reason"), j.getString("at")) }
}
data class TriggerDisposition(
    var fanout: MutableList<String>, var at: String, var filtered: Reason? = null,
    var evalId: String? = null, var decisionId: String? = null, var context: MutableList<String>? = null,
    var requeued: Boolean? = null, var handbacks: MutableList<Handback>? = null, var acked: MutableList<String>? = null
) : CoreRecord {
    override fun toJson() = json("fanout" to fanout, "at" to at, "filtered" to filtered, "evalId" to evalId,
        "decisionId" to decisionId, "context" to context, "requeued" to requeued, "handbacks" to handbacks, "acked" to acked)
    companion object { fun fromJson(j: JSONObject) = TriggerDisposition(j.strings("fanout"), j.getString("at"),
        j.optJSONObject("filtered")?.let(Reason::fromJson), j.stringOrNull("evalId"), j.stringOrNull("decisionId"),
        if (j.has("context")) j.strings("context") else null, j.boolOrNull("requeued"),
        if (j.has("handbacks")) j.records("handbacks", Handback::fromJson) else null,
        if (j.has("acked")) j.strings("acked") else null) }
}
data class Mandate(val strength: String, val policyVersion: String, val basis: NativeData,
                   val actor: ActorRef, val scope: String) : CoreRecord {
    override fun toJson() = json("strength" to strength, "policyVersion" to policyVersion, "basis" to basis,
        "actor" to actor, "scope" to scope)
    companion object { fun fromJson(j: JSONObject) = Mandate(j.getString("strength"), j.getString("policyVersion"),
        j.data("basis"), ActorRef.fromJson(j.getJSONObject("actor")), j.getString("scope")) }
}
data class Evaluation(
    val id: String, val threadKey: String, val triggerIds: List<String>, val strength: String,
    val actor: ActorRef, val basis: NativeData, val policyVersion: String, val startedAt: String,
    var deadline: String, val primary: String? = null, var delivered: String? = null, var pausedAt: String? = null
) : CoreRecord {
    override fun toJson() = json("id" to id, "threadKey" to threadKey, "triggerIds" to triggerIds,
        "strength" to strength, "actor" to actor, "basis" to basis, "policyVersion" to policyVersion,
        "startedAt" to startedAt, "deadline" to deadline, "primary" to primary, "delivered" to delivered, "pausedAt" to pausedAt)
    companion object { fun fromJson(j: JSONObject) = Evaluation(j.getString("id"), j.getString("threadKey"),
        j.strings("triggerIds"), j.getString("strength"), ActorRef.fromJson(j.getJSONObject("actor")), j.data("basis"),
        j.getString("policyVersion"), j.getString("startedAt"), j.getString("deadline"),
        j.stringOrNull("primary"), j.stringOrNull("delivered"), j.stringOrNull("pausedAt")) }
}
data class Thread(
    val key: String, val ref: ThreadRef, val createdAt: String,
    var subscriptions: MutableList<String> = mutableListOf(), var correlated: MutableList<String> = mutableListOf(),
    var pending: MutableList<String> = mutableListOf(), var meta: NativeData = emptyMap(), var lastAt: String? = null,
    var context: MutableList<String>? = null, var evaluating: Evaluation? = null, var expired: Int? = null
) : CoreRecord {
    override fun toJson() = json("key" to key, "ref" to ref, "createdAt" to createdAt, "subscriptions" to subscriptions,
        "correlated" to correlated, "pending" to pending, "meta" to meta, "lastAt" to lastAt,
        "context" to context, "evaluating" to evaluating, "expired" to expired)
    companion object { fun fromJson(j: JSONObject) = Thread(j.getString("key"), ThreadRef.fromJson(j.getJSONObject("ref")),
        j.getString("createdAt"), j.strings("subscriptions"), j.strings("correlated"), j.strings("pending"), j.data("meta"),
        j.stringOrNull("lastAt"), if (j.has("context")) j.strings("context") else null,
        j.optJSONObject("evaluating")?.let(Evaluation::fromJson), if (j.has("expired")) j.getInt("expired") else null) }
}
data class Decision(
    val id: String, val evalId: String, val threadKey: String, val triggerIds: List<String>,
    val policyVersion: String, val at: String, val kind: String, val reason: List<Reason>, val strength: String,
    val ticketId: String? = null, val mandate: Mandate? = null, val audit: NativeData? = null, var dismissed: Boolean? = null
) : CoreRecord {
    override fun toJson() = json("id" to id, "evalId" to evalId, "threadKey" to threadKey, "triggerIds" to triggerIds,
        "policyVersion" to policyVersion, "at" to at, "kind" to kind, "reason" to reason, "strength" to strength,
        "ticketId" to ticketId, "mandate" to mandate, "audit" to audit, "dismissed" to dismissed)
    companion object { fun fromJson(j: JSONObject) = Decision(j.getString("id"), j.getString("evalId"), j.getString("threadKey"),
        j.strings("triggerIds"), j.getString("policyVersion"), j.getString("at"), j.getString("kind"),
        j.records("reason", Reason::fromJson), j.getString("strength"), j.stringOrNull("ticketId"),
        j.optJSONObject("mandate")?.let(Mandate::fromJson), if (j.has("audit")) j.data("audit") else null, j.boolOrNull("dismissed")) }
}
data class Report(val state: String, val summary: String, val at: String) : CoreRecord {
    override fun toJson() = json("state" to state, "summary" to summary, "at" to at)
    companion object { fun fromJson(j: JSONObject) = Report(j.getString("state"), j.getString("summary"), j.getString("at")) }
}
data class Assignment(
    val id: String, var state: String, val createdAt: String, var startedAt: String? = null,
    var endedAt: String? = null, var endedReason: String? = null, var report: Report? = null,
    var deliveredAt: String? = null, var idleAt: String? = null
) : CoreRecord {
    override fun toJson() = json("id" to id, "state" to state, "createdAt" to createdAt, "startedAt" to startedAt,
        "endedAt" to endedAt, "endedReason" to endedReason, "report" to report, "deliveredAt" to deliveredAt, "idleAt" to idleAt)
    companion object { fun fromJson(j: JSONObject) = Assignment(j.getString("id"), j.getString("state"), j.getString("createdAt"),
        j.stringOrNull("startedAt"), j.stringOrNull("endedAt"), j.stringOrNull("endedReason"),
        j.optJSONObject("report")?.let(Report::fromJson), j.stringOrNull("deliveredAt"), j.stringOrNull("idleAt")) }
}
/** readRecorded distinguishes an absent readAt from explicit JSON null, as in upstream. */
data class TicketInput(
    val id: String, val kind: String, val at: String, val triggerId: String? = null, var note: String? = null,
    var human: Boolean? = null, var context: Boolean? = null, var readAt: String? = null,
    var readRecorded: Boolean = false, var deliveredTo: String? = null, var deliveredAt: String? = null,
    val from: String? = null, val to: String? = null, val effect: NativeData? = null,
    val decisionId: String? = null, val text: String? = null
) : CoreRecord {
    override fun toJson() = json("id" to id, "kind" to kind, "at" to at, "triggerId" to triggerId, "note" to note,
        "human" to human, "context" to context, "deliveredTo" to deliveredTo, "deliveredAt" to deliveredAt,
        "from" to from, "to" to to, "effect" to effect, "decisionId" to decisionId, "text" to text)
        .also { if (readRecorded) it.put("readAt", readAt ?: JSONObject.NULL) }
    companion object { fun fromJson(j: JSONObject) = TicketInput(j.getString("id"), j.getString("kind"), j.getString("at"),
        j.stringOrNull("triggerId"), j.stringOrNull("note"), j.boolOrNull("human"), j.boolOrNull("context"),
        j.stringOrNull("readAt"), j.has("readAt"), j.stringOrNull("deliveredTo"), j.stringOrNull("deliveredAt"),
        j.stringOrNull("from"), j.stringOrNull("to"), if (j.has("effect")) j.data("effect") else null,
        j.stringOrNull("decisionId"), j.stringOrNull("text")) }
}
data class TicketEnd(val at: String, val by: String, val outcome: String, val reason: String? = null) : CoreRecord {
    override fun toJson() = json("at" to at, "by" to by, "outcome" to outcome, "reason" to reason)
    companion object { fun fromJson(j: JSONObject) = TicketEnd(j.getString("at"), j.getString("by"),
        j.getString("outcome"), j.stringOrNull("reason")) }
}
data class Attention(val id: String, val question: String, val triggerId: String? = null) : CoreRecord {
    override fun toJson() = json("id" to id, "question" to question, "triggerId" to triggerId)
    companion object { fun fromJson(j: JSONObject) = Attention(j.getString("id"), j.getString("question"), j.stringOrNull("triggerId")) }
}
data class Close(val at: String, val outcome: String) : CoreRecord {
    override fun toJson() = json("at" to at, "outcome" to outcome)
    companion object { fun fromJson(j: JSONObject) = Close(j.getString("at"), j.getString("outcome")) }
}
data class Follow(val thread: String, var own: Boolean, var closed: Close? = null) : CoreRecord {
    override fun toJson() = json("thread" to thread, "own" to own, "closed" to closed)
    companion object { fun fromJson(j: JSONObject) = Follow(j.getString("thread"), j.getBoolean("own"), j.optJSONObject("closed")?.let(Close::fromJson)) }
}
data class Origin(val triggerId: String, val triggerIds: List<String>) : CoreRecord {
    override fun toJson() = json("triggerId" to triggerId, "triggerIds" to triggerIds)
    companion object { fun fromJson(j: JSONObject) = Origin(j.getString("triggerId"), j.strings("triggerIds")) }
}
data class Execution(val name: String, val directory: String, val assignment: String) : CoreRecord {
    override fun toJson() = json("name" to name, "directory" to directory, "assignment" to assignment)
    companion object { fun fromJson(j: JSONObject) = Execution(j.getString("name"), j.getString("directory"), j.getString("assignment")) }
}
data class DeliveryFailure(val error: String, val at: String) : CoreRecord {
    override fun toJson() = json("error" to error, "at" to at)
    companion object { fun fromJson(j: JSONObject) = DeliveryFailure(j.getString("error"), j.getString("at")) }
}
data class Ticket(
    val id: String, var title: String, val decisionId: String, val mandate: Mandate,
    var channels: MutableList<ChannelRef>, var assignments: MutableList<Assignment>, var inputs: MutableList<TicketInput>,
    var undelivered: MutableList<String>, val createdAt: String, var updatedAt: String, val origin: Origin,
    var ended: TicketEnd? = null, var attention: Attention? = null, var follows: MutableList<Follow>? = null,
    var answers: MutableList<String>? = null, var execution: Execution? = null, var delivery: DeliveryFailure? = null
) : CoreRecord {
    override fun toJson() = json("id" to id, "title" to title, "decisionId" to decisionId, "mandate" to mandate,
        "channels" to channels, "assignments" to assignments, "inputs" to inputs, "undelivered" to undelivered,
        "createdAt" to createdAt, "updatedAt" to updatedAt, "origin" to origin, "ended" to ended,
        "attention" to attention, "follows" to follows, "answers" to answers, "execution" to execution, "delivery" to delivery)
    companion object { fun fromJson(j: JSONObject) = Ticket(j.getString("id"), j.getString("title"), j.getString("decisionId"),
        Mandate.fromJson(j.getJSONObject("mandate")), j.records("channels", ChannelRef::fromJson),
        j.records("assignments", Assignment::fromJson), j.records("inputs", TicketInput::fromJson), j.strings("undelivered"),
        j.getString("createdAt"), j.getString("updatedAt"), Origin.fromJson(j.getJSONObject("origin")),
        j.optJSONObject("ended")?.let(TicketEnd::fromJson), j.optJSONObject("attention")?.let(Attention::fromJson),
        if (j.has("follows")) j.records("follows", Follow::fromJson) else null,
        if (j.has("answers")) j.strings("answers") else null, j.optJSONObject("execution")?.let(Execution::fromJson),
        j.optJSONObject("delivery")?.let(DeliveryFailure::fromJson)) }
}

fun threadKey(ref: ThreadRef): String = ref.source + ":" + ref.id
private val isoFormatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
private val compactOffset = Regex("([+-]\\d{2})(\\d{2})$")
fun isoTime(value: String): String {
    // Date.parse accepts both +08:00 and +0800. Canonicalize the offset before
    // parsing so all stored instants share Date.toISOString's lexical ordering.
    val timestamp = value.replace(compactOffset, "$1:$2")
    return try { isoFormatter.format(OffsetDateTime.parse(timestamp).toInstant()) }
        catch (_: Exception) { try { isoFormatter.format(Instant.parse(timestamp)) } catch (_: Exception) { value } }
}
fun instantTime(value: Instant): String = isoFormatter.format(value)

/** JSON.stringify string escaping, including controls and unpaired UTF-16 surrogates. */
private fun jsQuote(value: String): String = buildString {
    append('"')
    for (i in value.indices) {
        val c = value[i]
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000c' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> {
                val lone = c.isHighSurrogate() && (i + 1 == value.length || !value[i + 1].isLowSurrogate()) ||
                    c.isLowSurrogate() && (i == 0 || !value[i - 1].isHighSurrogate())
                if (c.code < 32 || lone) append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
            }
        }
    }
    append('"')
}
fun key(vararg values: String): String {
    val bytes = values.joinToString(",", "[", "]", transform = ::jsQuote).toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).take(16).joinToString("") { "%02x".format(it) }
}

fun liveTicket(ticket: Ticket) = ticket.ended == null
fun ticketOutcome(ticket: Ticket) = ticket.ended?.outcome
fun runningAssignment(ticket: Ticket) = ticket.assignments.firstOrNull { it.state == "running" }
fun latestAssignment(ticket: Ticket) = ticket.assignments.lastOrNull()
fun latestReport(ticket: Ticket) = ticket.assignments.lastOrNull { it.report != null }?.report
fun readUntil(ticket: Ticket, progress: Boolean = true): String =
    (ticket.assignments.map { it.idleAt ?: "" } +
        (ticket.assignments.lastOrNull { it.report != null && (progress || it.report!!.state != "progress") }?.report?.at ?: "")).maxOrNull() ?: ""
fun waitsForPerson(ticket: Ticket): Boolean {
    val report = latestAssignment(ticket)?.report ?: return false
    if (report.state != "blocked" && report.state != "failed") return false
    return ticket.inputs.none { it.kind == "trigger" && it.human == true && it.context != true && it.at > report.at }
}
fun settled(decision: Decision) = decision.kind !in listOf("stop", "unavailable") &&
    decision.reason.none { it.code in listOf("stopNotExplicit", "stopUnknown", "routed") }
fun reached(ticket: Ticket, trigger: Trigger, thread: (String) -> Thread?, context: Boolean = true): Boolean {
    if (ticket.origin.triggerId == trigger.id) return true
    val input = ticket.inputs.any { it.kind == "trigger" && it.triggerId == trigger.id }
    return trigger.threads.any { ref ->
        val current = thread(threadKey(ref))
        current?.subscriptions?.contains(ticket.id) == true && (context || current.context?.contains(ticket.id) != true)
    } || input && (context || !trigger.threads.all { thread(threadKey(it))?.context?.contains(ticket.id) == true })
}
fun followupOwners(trigger: Trigger, records: Repositories): List<String> {
    if (!trigger.human) return emptyList()
    val disposition = records.triggers.disposition(trigger.id) ?: return emptyList()
    if (disposition.requeued == true) return emptyList()
    val returned = disposition.handbacks.orEmpty().map { it.ticketId }.toSet()
    val reached = disposition.fanout.filter { it !in returned && disposition.context?.contains(it) != true }
    if (reached.isEmpty() || records.threads.get(threadKey(trigger.threads.first()))?.evaluating?.triggerIds?.contains(trigger.id) == true)
        return emptyList()
    return reached.filter { id ->
        val ticket = records.tickets.get(id)
        ticket != null && (liveTicket(ticket) || ticket.ended?.by != "human" &&
            ticket.inputs.any { it.kind == "trigger" && it.triggerId == trigger.id && it.id in ticket.undelivered })
    }
}
data class TicketStage(val stage: String, val action: String? = null) : CoreRecord {
    override fun toJson() = json("stage" to stage, "action" to action)
}
fun ticketStage(ticket: Ticket): TicketStage {
    if (ticket.ended != null) return TicketStage("ended")
    if (ticket.delivery != null) return TicketStage("person", "delivery")
    if (ticket.attention != null) return TicketStage("person", "answer")
    val assignment = latestAssignment(ticket)
    val report = assignment?.report?.state
    if (report == "ready") return TicketStage("person", "review")
    if (report in listOf("blocked", "failed") && waitsForPerson(ticket)) return TicketStage("person", report)
    if (assignment == null || assignment.state == "pending") return TicketStage("working", "queued")
    if (report == "waiting" || assignment.state == "ended") return TicketStage("idle")
    return TicketStage("working")
}
fun canRetry(ticket: Ticket) = liveTicket(ticket) && (waitsForPerson(ticket) || ticket.delivery != null)
