/* Pinned SuperAgent cards.ts, notices.ts and candidateCard projection used by Runtime. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.DomainEvent
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.followupOwners
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.ticketStage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerRelay
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletionStage

data class RuntimeNotice(val name:String,val value:JSONObject,val summary:String)
internal fun mergeJson(target:JSONObject,source:JSONObject):JSONObject {
    source.keys().forEach { target.put(it,source.get(it)) };return target
}
private val jsWhitespacePattern=Regex("[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")
internal fun collapseJsWhitespace(value:String):String=jsWhitespacePattern.replace(value," ")
fun preview(text:String)=collapseJsWhitespace(text).take(160)
fun ticketCardState(ticket:Ticket):String {
    ticket.ended?.let{return it.outcome}
    val stage=ticketStage(ticket)
    return when {stage.stage=="person"->"person/"+stage.action;stage.stage=="idle"->"idle";stage.stage=="working"&&stage.action!=null->"working/queued";else->"working"}
}
fun ticketCard(ticket:Ticket):JSONObject {
    val card=JSONObject().put("ticket_id",ticket.id).put("title",ticket.title).put("state",ticketCardState(ticket))
        .put("strength",ticket.mandate.strength).put("preview",preview(latestReport(ticket)?.summary.orEmpty())).put("read","ticket/"+ticket.id)
    val follows=ticket.follows.orEmpty().filter{it.thread.startsWith("github:")}
    (follows.lastOrNull{it.closed==null}?:follows.lastOrNull())?.thread?.substringAfter("github:")?.toDoubleOrNull()?.takeIf{it.isFinite()&&it!=0.0}?.let{card.put("pr_number",it)}
    ticket.ended?.let{card.put("ended",JSONObject().put("at",it.at).put("by",it.by).put("reason",it.reason?:it.outcome))}
    ticket.attention?.let{attention->card.put("attention",JSONObject().put("question",attention.question).also{attention.triggerId?.takeIf(String::isNotEmpty)?.let{id->it.put("trigger_id",id)}})}
    return card
}
fun relatedTickets(tickets:List<Ticket>):JSONObject {
    val sorted=tickets.sortedWith(compareBy<Ticket>{it.ended!=null}.thenByDescending{it.createdAt})
    return JSONObject().put("related_tickets",JSONArray(sorted.take(8).map(::ticketCard))).put("tickets_total",tickets.size)
}
fun triggerCard(trigger:Trigger):JSONObject=JSONObject().put("trigger_id",trigger.id).put("source",trigger.source)
    .put("actor",trigger.actor.id).put("thread",threadKey(trigger.threads.first())).put("human",trigger.human).put("at",trigger.at)
    .put("preview",preview(trigger.text)).put("chars",trigger.text.length).put("read","trigger/"+trigger.id)
    .also { card->trigger.url?.takeIf(String::isNotEmpty)?.let{card.put("source_url",it)} }
private fun brief(ticket:Ticket)=ticketCard(ticket).also{it.remove("preview")}
private fun receiptNotice(value:JSONObject,summary:String)=RuntimeNotice(key("receipt",UUID.randomUUID().toString()),value,summary)
fun eventNotice(event:DomainEvent,ticket:(String)->Ticket?):RuntimeNotice? {
    val data=event.data
    return when(event.type) {
        "ticket.ended"->{
            val id=data["ticketId"] as String;val reason=data["reason"]?:data["outcome"];val ended=ticket(id)
            val value=if(ended!=null)JSONObject().put("ticket_ended",brief(ended)) else
                JSONObject().put("ticket_ended",id).put("by",data["by"]).put("outcome",data["outcome"]).put("reason",reason).put("at",event.at)
            receiptNotice(value,"Ticket "+id+" ended ("+reason+")")
        }
        "trigger.requeued"->{
            val id=data["triggerId"] as String
            receiptNotice(JSONObject().put("trigger_requeued",id).put("read","trigger/"+id).put("at",event.at),"Trigger "+id+" queued for a fresh assessment")
        }
        "thread.unsubscribed"->{
            val thread=data["threadKey"] as String
            if(data["by"]=="person")RuntimeNotice("subscription:"+thread,JSONObject()
                .put("subscription_changes",JSONArray().put(JSONObject().put("thread",thread).put("removed",true))).put("at",event.at),
                "Removed the subscriptions on thread "+thread)
            else receiptNotice(JSONObject().put("thread_unrelated",JSONObject().put("ticket_id",data["ticketId"]).put("thread",thread).put("reason",data["reason"]))
                .put("at",event.at).put("note","Its Executor found this thread unrelated after reading it; attach later triggers there to this ticket only when they point at it explicitly."),
                "Ticket "+data["ticketId"]+" no longer follows thread "+thread+": "+data["reason"])
        }
        else->null
    }
}
/**
 * A report up to one default resource page arrives whole, so the orchestrator answers from it without
 * another read; only a longer one is cut and names where the rest is.
 */
internal const val RESULT_RELAY_CHARS = 4000
fun resultRelay(ticket:Ticket,state:String,text:String,replyTo:String?=null):WorkerRelay {
    val report=JSONObject().put("kind","worker_report").put("ticket",brief(ticket)).put("trigger_id",ticket.origin.triggerId)
        .put("state",state).put("summary",text.take(RESULT_RELAY_CHARS))
    if(text.length>RESULT_RELAY_CHARS)report.put("chars",text.length).put("read","ticket/"+ticket.id+"/result")
    if(!replyTo.isNullOrEmpty())report.put("answer_to",replyTo)
    return WorkerRelay("report:"+key("worker-result",ticket.id,ticket.updatedAt,text),jsonText(report),
        ticket.id,state=="ready")
}
fun reportRelay(ticket:Ticket,report:WorkerReport):WorkerRelay? {
    val asked=ticket.attention.takeIf{!report.question.isNullOrEmpty()}
    if(asked!=null)return WorkerRelay("attention:"+ticket.id+":"+asked.id,JSONObject().put("kind","worker_attention")
        .put("ticket",brief(ticket)).put("state",report.state).put("read","ticket/"+ticket.id+"/result").let(::jsonText))
    if(report.state=="progress"&&report.answers.isNullOrEmpty())return null
    return resultRelay(ticket,report.state,report.summary,report.answers)
}
fun followupNotice(store:Store,sources:SourceRegistry,triggerId:String):WorkerRelay? {
    val trigger=store.triggers.get(triggerId)?:return null
    if(followupOwners(trigger,store).isEmpty())return null
    val disposition=store.triggers.disposition(triggerId)?:return null
    val tickets=disposition.fanout.mapNotNull {id->store.tickets.get(id)?.takeIf(::liveTicket)?.let {
        JSONObject().put("ticket_id",id).put("title",it.title).put("state",ticketCardState(it))
            .also{card->if(disposition.context?.contains(id)==true)card.put("context",true)}
    }}
    if(tickets.isEmpty())return null
    val parent=sources.repliesTo(trigger)?.let(store.triggers::get)
    val value=mergeJson(JSONObject().put("kind","follow_up"),triggerMessage(trigger,repliesTo=parent))
        .put("delivered_to",JSONArray(tickets)).put("note","Its ticket's worker has it and decides; act only if the person asks to stop the work (orchestrator_route kind stop with this trigger_id).")
    return WorkerRelay("followup:"+trigger.id,jsonText(value))
}
fun candidateCard(store:Store,sources:SourceRegistry,candidate:Candidate,
                  sourceLink:(Trigger)->CompletionStage<Map<String,String>>):CompletionStage<JSONObject> {
    val primary=candidate.triggers.last()
    val mode=store.settings().eval.mode
    val referenced=Regex("#\\d+|https?://[^\\s)>\\]]+").findAll(primary.text).flatMap{sources.find(it.value).threads.asSequence()}
        .flatMap{store.threads.get(it)?.subscriptions.orEmpty().asSequence()}.distinct().filter{id->candidate.tickets.none{it.id==id}}
        .mapNotNull(store.tickets::get).take(4).toList()
    val handbacks=candidate.triggers.flatMap{trigger->store.triggers.disposition(trigger.id)?.handbacks.orEmpty().map {
        JSONObject().put("trigger_id",trigger.id).put("ticket_id",it.ticketId).put("reason",it.reason)
    }}
    val others=candidate.triggers.filter{it.id!=primary.id}
    val delivered=store.triggers.disposition(primary.id)?.fanout.orEmpty()
    return sourceLink(primary).thenApply {link->
        val result=triggerMessage(primary,link,repliesTo=sources.repliesTo(primary)?.let(store.triggers::get))
            .put("strength",candidate.strength).put("mode",mode)
        if(others.isNotEmpty())result.put("batch",JSONArray(others.map(::triggerCard)))
        if(handbacks.isNotEmpty())result.put("handed_back",JSONArray(handbacks))
        mergeJson(result,relatedTickets(candidate.tickets))
        if(delivered.isNotEmpty())result.put("delivered_to",JSONArray(delivered))
        if(referenced.isNotEmpty())result.put("referenced_tickets",JSONArray(referenced.map(::ticketCard)))
        result.put("next_action",if(candidate.strength=="explicit")"Route it with orchestrator_route as dispatch says: accept, attach, stop or ignore."
            else "Ignore it with orchestrator_route if the card shows it touches no enabled rule; else assess it with orchestrator_eval, orchestrator_eval_read, then orchestrator_eval_decide.")
    }
}
