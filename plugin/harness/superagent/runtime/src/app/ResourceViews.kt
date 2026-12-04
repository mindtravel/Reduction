/* Pinned SuperAgent app/cards.ts projections not already owned by RuntimeMessages. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketInput
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.TriggerDisposition
import com.mindtravel.reduction.plugin.harness.superagent.core.reasonText
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.batchLine
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.inputResource
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import org.json.JSONArray
import org.json.JSONObject

const val RESOURCE_INPUTS = 10
const val RESOURCE_ASSIGNMENTS = 3
data class TicketThread(val thread: String, val context: Boolean = false, val bound: Boolean = false) {
    fun toJson() = JSONObject().put("thread", thread).also { if (context) it.put("context", true); if (bound) it.put("bound", true) }
}
fun inputLine(ticket: Ticket, input: TicketInput, worker: Boolean = false): JSONObject {
    val value = JSONObject().put("kind", input.kind).put("at", input.at)
    when {
        input.kind == "trigger" || input.kind == "resumed" -> value.put("trigger_id", input.triggerId)
        input.kind == "reopen" && !worker -> value.put("decision_id", input.decisionId)
        input.kind != "text" -> value.put("read", inputResource(ticket.id, input.id))
        input.text.orEmpty().length <= 80 -> value.put("text", input.text.orEmpty())
        else -> value.put("preview", preview(input.text.orEmpty()).take(80)).put("chars", input.text.orEmpty().length)
            .put("read", inputResource(ticket.id, input.id))
    }
    if (input.id in ticket.undelivered) value.put("undelivered", true)
    return value
}
fun assignmentLine(ticket: Ticket, item: Assignment): JSONObject = JSONObject().put("id", item.id)
    .put("state", item.state).put("at", item.createdAt).also { value ->
        item.endedReason?.let { value.put("ended_reason", reasonText(Reason(it))) }
        item.report?.let { report -> value.put("report", JSONObject().put("state", report.state).put("at", report.at)
            .put("preview", preview(report.summary).take(100)).put("chars", report.summary.length)
            .put("read", "ticket/" + ticket.id + "/report/" + item.id)) }
    }
/** Long offsets are clamped only at the collection boundary, never narrowed before checking. */
fun <T, L> newestPage(items: List<T>, offset: Long, size: Int, line: (T) -> L, next: String): JSONObject {
    require(offset >= 0 && size >= 0)
    val start = minOf(offset, items.size.toLong()).toInt()
    val count = minOf(size, items.size - start)
    val page = (start until start + count).map { line(items[items.lastIndex - it]) }
    return JSONObject().put("items", JSONArray(page)).also {
        if (start + count < items.size) it.put("next_resource", next).put("next_offset", offset + count)
    }
}
fun ticketDetails(ticket: Ticket, threads: List<TicketThread>, batch: List<Trigger>, worker: Boolean = false): JSONObject =
    ticketCard(ticket).also { value ->
        value.remove("preview"); value.put("trigger_id", ticket.origin.triggerId)
        if (batch.isNotEmpty()) value.put("batch", JSONArray(batch.map(::batchLine)))
        if (!worker) value.put("decision_id", ticket.decisionId)
        value.put("threads", JSONArray(threads.map(TicketThread::toJson)))
        ticket.execution?.let { value.put("directory", it.directory) }
        value.put("scope", ticket.mandate.scope).put("requested_by", ticket.mandate.actor.id)
            .put("assignments", newestPage(ticket.assignments, 0, RESOURCE_ASSIGNMENTS, { assignmentLine(ticket, it) }, "ticket/" + ticket.id + "/assignments"))
            .put("inputs", newestPage(ticket.inputs, 0, RESOURCE_INPUTS, { inputLine(ticket, it, worker) }, "ticket/" + ticket.id + "/inputs"))
            .put("assignment", "ticket/" + ticket.id + "/assignment").put("result", "ticket/" + ticket.id + "/result")
            .put("transcript", "ticket/" + ticket.id + "/transcript")
    }
fun threadCard(thread: AgentThread, label: String): JSONObject = JSONObject().put("thread", thread.key)
    .put("label", label).put("source", thread.ref.source).put("tickets", JSONArray(thread.subscriptions))
    .put("pending", thread.pending.size).put("read", "thread/" + thread.key).also { value ->
        thread.evaluating?.let { value.put("evaluating", JSONObject().put("since", it.startedAt).put("deadline", it.deadline)) }
        thread.meta["pollError"]?.takeIf(::resourceTruthy)?.let { value.put("error", preview(resourceString(it))) }
        thread.meta["url"]?.takeIf(::resourceTruthy)?.let { value.put("url", it) }
    }
fun decisionCard(decision: Decision): JSONObject = JSONObject().put("decision_id", decision.id)
    .put("kind", decision.kind).put("reason", reasonText(decision.reason)).put("strength", decision.strength)
    .put("thread", decision.threadKey).put("trigger_ids", JSONArray(decision.triggerIds)).put("at", decision.at)
    .put("read", "decision/" + decision.id).also { if (!decision.ticketId.isNullOrEmpty()) it.put("ticket_id", decision.ticketId) }
fun decisionDetails(decision: Decision): JSONObject = decisionCard(decision).also { value ->
    decision.mandate?.let { value.put("mandate", it.toJson().also { mandate -> mandate.remove("policyVersion") }) }
    decision.audit?.let { value.put("audit", JSONObject(PolicyJson.stringify(it))) }
}
fun resourceTriggerCard(trigger: Trigger, disposition: TriggerDisposition?): JSONObject = triggerCard(trigger).also { value ->
    disposition?.let { item ->
        val shown = JSONObject().put("delivered_to", JSONArray(item.fanout))
        item.filtered?.let { shown.put("filtered", reasonText(it)) }
        item.decisionId?.takeIf(String::isNotEmpty)?.let { shown.put("decision_id", it) }
        value.put("disposition", shown)
    }
}
/** UTF-16 units match JS String.slice, including a page boundary between surrogate halves. */
fun textPage(resource: String, text: String, offset: Long, limit: Int): JSONObject {
    require(offset >= 0 && limit >= 0)
    val start = minOf(offset, text.length.toLong()).toInt()
    val end = start + minOf(limit, text.length - start)
    return JSONObject().put("resource", resource).put("offset", offset).put("total_chars", text.length)
        .put("next_offset", if (end < text.length) end.toLong() else JSONObject.NULL).put("text", text.substring(start, end))
}
private fun resourceTruthy(value: Any?): Boolean = when (value) {
    null, JSONObject.NULL, false -> false
    is String -> value.isNotEmpty()
    is Number -> value.toDouble() != 0.0 && !value.toDouble().isNaN()
    else -> true
}
private fun resourceString(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is Map<*, *>, is JSONObject -> "[object Object]"
    is Iterable<*> -> value.joinToString(",") { if (it == null) "" else resourceString(it) }
    is Number -> PolicyJson.stringify(value)
    else -> value.toString()
}

/** The labels use upstream views/text.ts, while model-facing card previews preserve code/HTML. */
internal fun resourceThreadTitle(store: Store, thread: AgentThread): String {
    (thread.meta["label"] as? String)?.takeIf(String::isNotEmpty)?.let { return it }
    val first = store.read.firstTrigger(thread.key, true) ?: store.read.firstTrigger(thread.key) ?: return thread.key
    return resourcePlain(resourceReadable(first.text)).take(80)
}
private const val RESOURCE_SPACE_CLASS = "[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]"
private val RESOURCE_SPACE = Regex(RESOURCE_SPACE_CLASS + "+")
private fun resourceTrim(text: String) = text.replace(Regex("^" + RESOURCE_SPACE_CLASS + "+|" + RESOURCE_SPACE_CLASS + "+$"), "")
private fun resourcePlain(text: String): String {
    val comments = Regex("<!--[\\s\\S]*?-->")
    val tags = Regex("</?[a-zA-Z][^>]*>")
    val entities = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "#39" to "'", "nbsp" to " ")
    val without = text.replace(comments, "").replace(tags, "").replace(Regex("&(amp|lt|gt|quot|#39|nbsp);")) { entities.getValue(it.groupValues[1]) }
        .replace(comments, "").replace(tags, "")
    return resourceTrim(without.replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)|\\[Image: [^\\]]*\\]"), "[image]")
        .replace(Regex("\\[([^\\]]+)\\]\\((?:[^)]*)\\)"), "$1")
        .replace(Regex("^#{1,6}" + RESOURCE_SPACE_CLASS + "+", RegexOption.MULTILINE), "")
        .replace(Regex("^" + RESOURCE_SPACE_CLASS + "*[-*]" + RESOURCE_SPACE_CLASS + "*", RegexOption.MULTILINE), "")
        .replace(Regex("(\\*\\*|__|\\x60)"), "").replace(RESOURCE_SPACE, " "))
}
private fun resourceReadable(text: String): String {
    val match = Regex("^(?:([^\\n{\\[]{1,200}): )?(\\{[\\s\\S]*\\}|\\[[\\s\\S]*\\])$").matchEntire(resourceTrim(text)) ?: return text
    fun scalar(item: Any?) = item !is Map<*, *> && item !is List<*>
    fun inline(item: Any?): String = when (item) {
        null -> ""
        is Map<*, *> -> item.values.map { inline(it) }.filter(String::isNotEmpty).joinToString(" · ")
        is List<*> -> item.map { inline(it) }.filter(String::isNotEmpty).joinToString(", ")
        else -> resourceString(item)
    }
    fun lines(item: Any?): List<String> = when {
        item is List<*> && !item.all(::scalar) -> item.map { "- " + inline(it) }
        item is Map<*, *> -> item.flatMap { (name, value) ->
            if (scalar(value) || value is List<*> && value.all(::scalar)) listOf(name.toString() + ": " + inline(value))
            else listOf(name.toString() + ":") + lines(value)
        }
        else -> listOf(inline(item))
    }
    return try { (listOf(match.groupValues[1]).filter(String::isNotEmpty) + lines(PolicyJson.parse(match.groupValues[2]))).joinToString("\n") }
        catch (_: Exception) { text }
}
