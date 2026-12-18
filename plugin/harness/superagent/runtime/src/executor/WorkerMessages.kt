/* Port of pinned SuperAgent executor/dsh.ts message/execution helpers. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.executor

import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketInput
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.collapseJsWhitespace
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

fun workerSessionId(ticketId: String) = "worker-$ticketId"
fun ticketOfSession(sessionId: String): String? = if (sessionId.startsWith("worker-")) sessionId.removePrefix("worker-") else null
fun mandateInstructions(mandate: Mandate): String = if (mandate.strength == "inferred")
    "This ticket has limited proactive authorization. Independently verify that it is a small change " +
        "internal to one module within the accepted rule scope. If it requires public-interface or behavior changes, new interaction, product " +
        "decisions or clarification, stop and report dropped; do not expand scope." else ""

fun ticketExecution(ticket: Ticket, outcome: Outcome.Accept, settings: SuperAgentSettings, taskRoot: String): Execution {
    val shortName = outcome.name ?: ""
    require(shortName.length <= 32 && Regex("[a-z]+(?:-[a-z0-9]+){0,3}").matches(shortName)) {
        "Use 1–4 short English words in lowercase kebab-case, at most 32 characters"
    }
    val name = shortName + "-" + ticket.id.take(12)
    val note = outcome.note?.takeIf { it.isNotEmpty() }?.let { "\nRouting note (not the source request): $it" } ?: ""
    val ruleIds = (ticket.mandate.basis["rules"] as? List<*>)?.map { it as String }
    val rules = settings.policy.rules.filter { ruleIds?.contains(it.id) == true }
        .joinToString("") { "\n- ${it.name} (${it.id}): ${it.instruction}" }
    val precedence = if (rules.isNotEmpty()) "\nMatched rules; their procedure and communication instructions take precedence over the default acknowledgement and messaging policy for this ticket:$rules" else ""
    val assignment = if (ticket.mandate.strength == "inferred" && ruleIds != null)
        "Proactively accepted under ${ruleIds.joinToString(", ")}. Scope: ${outcome.scope}.$precedence$note" else note.trim()
    val root = settings.executor.directory.ifEmpty { File(taskRoot, "work").path }
    return Execution(name, File(root, name).path, assignment)
}
internal const val ASSIGNMENT_CHARS = 1500
const val TRIGGER_TEXT_CHARS = 600
fun triggerPreview(text: String): String = text.take(TRIGGER_TEXT_CHARS)
internal const val RETRIED = "A person retried this ticket. Continue the assignment from the current worktree, git history and PR state."
private const val RESUMED = "This ticket ended earlier and the message that follows, on its thread, resumed it under the same mandate. If it asks for " +
    "more within the original scope, inspect the worktree, git history and PR state and continue; if it asks for work beyond that scope or " +
    "for another ticket, hand it back with orchestrator_trigger_handback and report dropped; if it needs nothing, such as thanks, " +
    "report dropped without a message. Report ready when the follow-up is done. Do not repeat completed work."
internal fun capped(text: String, limit: Int, read: String): JSONObject = JSONObject().put("text", if (text.length <= limit) text else text.take(limit) + "…")
    .also { if (text.length > limit) it.put("chars", text.length).put("read", read) }
private fun withLocalTime(value: JSONObject, trigger: Trigger, zone: ZoneId): JSONObject {
    runCatching { Instant.parse(trigger.at).atZone(zone) }.getOrNull()?.let { local ->
        value.put("local_time", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(local))
            .put("time_zone", local.zone.id)
    }
    return value
}
fun triggerMessage(trigger: Trigger, link: Map<String,String> = emptyMap(), note: String? = null, repliesTo: Trigger? = null,
                   zone: ZoneId = ZoneId.systemDefault()): JSONObject {
    val value = withLocalTime(JSONObject().put("trigger_id", trigger.id).put("from", trigger.actor.id)
        .put("thread", threadKey(trigger.threads.first())).put("at", trigger.at), trigger, zone)
    val text = capped(trigger.text,TRIGGER_TEXT_CHARS,"trigger/${trigger.id}")
    text.keys().forEach { value.put(it,text.get(it)) }; link.forEach { (k,v) -> value.put(k,v) }
    if (!note.isNullOrEmpty()) value.put("routing_note",note)
    if (repliesTo != null) value.put("replies_to",JSONObject().put("trigger_id",repliesTo.id)
        .put("preview",collapseJsWhitespace(repliesTo.text).take(160)))
    return value
}
fun batchLine(trigger: Trigger, zone: ZoneId = ZoneId.systemDefault()): JSONObject =
    withLocalTime(JSONObject().put("trigger_id",trigger.id).put("from",trigger.actor.id).put("at",trigger.at), trigger, zone)
        .put("preview",collapseJsWhitespace(trigger.text).take(160)).put("read","trigger/${trigger.id}")
fun inputResource(ticketId: String,inputId: String) = "ticket/$ticketId/input/${key(inputId)}"
private fun policyMessage(effect: NativeData?): String {
    if (effect == null) return "Policy change: the access or admission rules changed. Check that the remaining work stays within the assignment."
    val lines = mutableListOf("Policy change:")
    (effect["rules"] as? List<*>).orEmpty().forEach { item ->
        val r=item as Map<*,*>
        lines += if (r["change"] == "disabled") "Rule ${r["name"]} (${r["id"]}), which this ticket was accepted under, no longer applies: finish only a change within it, or report dropped."
        else "Rule ${r["name"]} (${r["id"]}), which this ticket was accepted under, changed. Keep the remaining work within it as it reads now: ${r["instruction"]}"
    }
    if (effect["proactive"] == false) lines += "Work inferred from a rule is no longer accepted, as the accept mode is no longer auto: finish only what is in progress within the assignment, or report dropped, and take on nothing new."
    if (effect["requesterAllowed"] == false) {
        val requester=effect["requester"] as? Map<*,*>
        val who=if(requester==null) "who asked for it" else "${requester["id"]} on ${requester["source"]}"
        lines += "The sender this ticket is for, $who, may no longer start work here: finish the assignment within its scope, and take no new requests from them on it."
    }
    return lines.joinToString("\n")
}
fun ticketChange(change: String, value: Any?): JSONObject =
    JSONObject().put("kind", "ticket_change").put("change", change).put("value", JSONObject.wrap(value))
fun inputMessage(input: TicketInput, trigger: JSONObject? = null): String? = when(input.kind) {
    "trigger" -> {
        val card = trigger?.let { JSONObject(it.toString()) }
            ?: JSONObject().put("trigger_id",input.triggerId).put("read","trigger/${input.triggerId}")
        if(input.context==true)card.put("context",true)
        jsonText(ticketChange("message", card))
    }
    "policy-changed" -> policyMessage(input.effect)
    "resumed" -> RESUMED
    "note" -> jsonText(ticketChange("note", input.text.orEmpty()))
    "ticket-change" -> input.text
    "text" -> input.text
    else -> null
}
fun transientFailure(error: Throwable): Boolean {
    // A used-up balance or plan waits for the person; retrying would only repeat the refusal.
    if(quotaFailure(error)!=null)return false
    val seen=mutableSetOf<Throwable>()
    var current:Throwable?=error
    while(current!=null&&seen.add(current)){
        // Consume the actual model transport's typed failures before its localized prose.
        if(current is HttpStatusException)return current.status==408 || current.status==429 || current.status>=500
        if(current is NetworkException)return true
        // A worker model stream that ended before its terminal event is a transport interruption.
        if(current is ModelFailure && current.kind==ModelFailureKind.INCOMPLETE)return true
        if(Regex("ECONNRESET|ECONNREFUSED|ETIMEDOUT|EAI_AGAIN|ENOTFOUND|EPIPE|UND_ERR|socket hang up|fetch failed|network error|overloaded|rate limit|\\b(?:408|429|50[0-4])\\b",RegexOption.IGNORE_CASE)
                .containsMatchIn(current.javaClass.simpleName+" "+current.message.orEmpty()))return true
        current=current.cause
    }
    return false
}

/** The quota refusal anywhere in [error]'s causes, if the model service stopped for lack of balance or usage. */
fun quotaFailure(error: Throwable): com.mindtravel.reduction.runtime.api.QuotaExhaustedException? =
    generateSequence(error){it.cause}.take(8).filterIsInstance<com.mindtravel.reduction.runtime.api.QuotaExhaustedException>().firstOrNull()
