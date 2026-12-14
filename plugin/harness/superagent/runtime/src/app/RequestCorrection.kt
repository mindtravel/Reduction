package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import java.time.Instant

// Only a standalone, unambiguous reference to the previous message may preempt the router.
// A question, quoted fragment or "不要忽略上一条" is left to the normal conversation.
private const val previous = "(?:上一(?:条|句)|刚才(?:的|那条|那句|那件事))(?:消息|请求|指令|任务)?"
private const val withdraw = "(?:忽略|撤回|取消)"
private val withdrawPrevious = Regex("(?:我?说[岔错]了)?(?:请)?(?:$withdraw(?:掉)?$previous|$previous(?:请)?(?:$withdraw|不用做了|别做了))(?:吧)?[。！!.]?")
private val retractSlip = Regex("我?说[岔错]了(?:请)?忽略(?:掉|吧)?[。！!.]?")
private fun withdrawalKey(id: String) = "conversation-withdrawn:$id"

fun withdrawsPrevious(input: String): Boolean {
    if (input.length > 60) return false
    val text = input.filterNot { it.isWhitespace() || it == '，' || it == ',' }
    return withdrawPrevious.matches(text) || retractSlip.matches(text)
}

/** Called only with the user's own beta conversation trigger, never an agent's rewritten handover. */
fun Store.receiveConversation(engine: Engine, trigger: Trigger, previousId: String? = null): String = synchronized(engine) {
    atomic {
        val result = engine.receive(trigger)
        if (result != "stored" || !trigger.human || trigger.source != "assistant" || trigger.channel != null ||
            (trigger.meta["attachments"] as? List<*>)?.isNotEmpty() == true) return@atomic result
        if (!withdrawsPrevious(trigger.text)) return@atomic result

        val conversation = trigger.meta["conversationId"] as? String ?: return@atomic result
        val since = instantTime(Instant.parse(trigger.at).minusSeconds(120))
        val recent = values("SELECT value FROM trigger WHERE at>=? AND at<=? AND id<>? " +
            "AND json_extract(value,'$.human')=1 AND json_extract(value,'$.meta.conversationId')=? ORDER BY at DESC LIMIT 2",
            since,trigger.at,trigger.id,conversation).map(Trigger::fromJson)
        val target = recent.firstOrNull() ?: return@atomic result
        if (previousId != null && target.id != previousId) return@atomic result
        if (target.at == trigger.at || recent.getOrNull(1)?.at == target.at ||
            target.source != trigger.source || target.channel != null || target.actor != trigger.actor ||
            listOf("libraryId","workspaceId","workspaceBinding","conversationId").any { key ->
                (trigger.meta[key] as? String).isNullOrBlank() || trigger.meta[key] != target.meta[key]
            }) return@atomic result

        val decision = triggers.disposition(target.id)?.decisionId?.let(decisions::get)
        if (decision != null && decision.kind != "accept") return@atomic result
        set(withdrawalKey(target.id),trigger.id)
        set(withdrawalKey(trigger.id),trigger.id)
        decision?.ticketId?.let(tickets::get)?.takeIf { it.origin.triggerId == target.id && liveTicket(it) }
            ?.let { engine.stopTicket(it.id,"本人撤回了上一条请求") }
        result
    }
}

/** The decision and ticket share the same transaction. Refusing here rolls back both. */
internal fun Store.requireCurrentRequest(ticket: Ticket) {
    if (ticket.origin.triggerIds.any { get(withdrawalKey(it)) != null })
        throw UserError("notAdmissible",mapOf("reason" to "本人已撤回请求，请勿重试"))
}
