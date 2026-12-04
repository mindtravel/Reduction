/* Kotlin port of pinned app/views/records.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.Repositories
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRepository
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketRepository
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketStage
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.canRetry
import com.mindtravel.reduction.plugin.harness.superagent.core.followupOwners
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.settled
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.ticketStage
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.allowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.listedBot
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import org.json.JSONObject

fun ownersOf(store:Store):(Trigger)->List<String> {
    val ticketCache=mutableMapOf<String,Ticket?>();val threadCache=mutableMapOf<String,AgentThread?>()
    val records=object:Repositories by store {
        override val tickets=object:TicketRepository by store.tickets {
            override fun get(id:String):Ticket? {if(!ticketCache.containsKey(id))ticketCache[id]=store.tickets.get(id);return ticketCache[id]}
        }
        override val threads=object:ThreadRepository by store.threads {
            override fun get(key:String):AgentThread? {if(!threadCache.containsKey(key))threadCache[key]=store.threads.get(key);return threadCache[key]}
        }
    }
    return {followupOwners(it,records)}
}
class ViewSnapshot(private val host:ViewHost):ViewHost by host {
    private val settings=store.settings()
    private val rules=settings.policy.rules.associate {it.id to it.name}
    private val subscribed by lazy {
        val result=linkedMapOf<String,MutableList<AgentThread>>()
        store.read.subscribedThreads().forEach{thread->thread.subscriptions.forEach{id->result.getOrPut(id){mutableListOf()}.add(thread)}}
        result
    }
    val owners=ownersOf(store)
    fun threadsOf(id:String):List<AgentThread> = subscribed[id].orEmpty()
    fun rule(id:String)=obj("id" to id,"name" to (rules[id]?:id))
    fun actor(value:ActorRef,human:Boolean?=null):JSONObject {
        val result=obj("source" to value.source,"id" to value.id)
        if(value.id.isEmpty())return result
        val entry=allowedSender(settings,value)?:listedBot(settings,value)
        val unnamed=sourcePresentation(value.source)?.policy
        val name=if(entry!=null)Localized(entry.name?.takeIf(String::isNotEmpty)?:entry.id,entry.name?.takeIf(String::isNotEmpty)?:entry.id)
            else (if(human==false)unnamed?.unnamedBot else unnamed?.unnamedPerson)?:Localized(value.id,value.id)
        return result.put("name",wire(name))
    }
}
fun awaitingEval(store:Store,owners:(Trigger)->List<String>,thread:AgentThread)=thread.pending.filter { id->
    store.triggers.get(id)?.let{owners(it).isEmpty()}?:true
}
fun triggerView(view:ViewSnapshot,trigger:Trigger,threadDecisions:List<Decision>?=null):JSONObject {
    val store=view.store;val disposition=store.triggers.disposition(trigger.id)
    val home=store.threads.get(threadKey(trigger.threads.first()))
    val decision=disposition?.decisionId?.let(store.decisions::get)?:
        (threadDecisions?:home?.let{store.decisions.byThread(it.key)}.orEmpty()).lastOrNull{trigger.id in it.triggerIds}
    val delivered=view.owners(trigger).isNotEmpty()
    val queued=home?.pending?.contains(trigger.id)==true&&!delivered
    val evaluating=home?.evaluating?.triggerIds?.contains(trigger.id)==true
    val decided=!disposition?.acked.isNullOrEmpty()||decision?.let(::settled)==true
    val unjudged=disposition?.filtered!=null||decision?.kind=="unavailable"||delivered||
        !disposition?.fanout.isNullOrEmpty()&&!decided||decision!=null&&!decided
    return obj("id" to trigger.id,"source" to trigger.source,"actor" to view.actor(trigger.actor,trigger.human),
        "human" to trigger.human,"at" to trigger.at,"text" to plain(readable(trigger.text),true),"preview" to preview(trigger.text),
        "url" to trigger.url,"threads" to trigger.threads.map(::threadKey),"actions" to obj("requeue" to (trigger.human&&!queued&&!evaluating&&unjudged)),
        "disposition" to obj("queued" to queued,"evaluating" to evaluating,"delivered" to delivered,"filtered" to disposition?.filtered,
            "fanout" to disposition?.fanout.orEmpty(),"handbacks" to disposition?.handbacks.orEmpty().map {
                merge(it.toJson(),obj("title" to (store.tickets.get(it.ticketId)?.title?:it.ticketId)))
            },"decision" to decision?.let{obj("id" to it.id,"outcome" to outcomeOf(it),"reason" to it.reason,"ticketId" to it.ticketId)}))
}
private fun ticketNote(ticket:Ticket,stage:TicketStage):JSONObject? {
    if(stage.stage!="person")return null
    if(stage.action=="answer"&&ticket.attention!=null)return obj("text" to preview(ticket.attention!!.question),"error" to false)
    if(stage.action=="delivery"&&ticket.delivery!=null)return obj("text" to preview(ticket.delivery!!.error),"error" to true)
    val summary=latestReport(ticket)?.summary?.takeIf(String::isNotEmpty)?:return null
    if(stage.action !in listOf("blocked","failed"))return null
    return obj("text" to preview(summary.substringBefore('\n')),"error" to (stage.action=="failed"))
}
fun ticketSummary(ticket:Ticket):JSONObject {
    val stage=ticketStage(ticket)
    return merge(obj("id" to ticket.id,"title" to ticket.title,"state" to if(liveTicket(ticket))"open" else "ended",
        "note" to ticketNote(ticket,stage),"actions" to obj("retry" to canRetry(ticket),"stop" to liveTicket(ticket)),
        "strength" to ticket.mandate.strength,"ended" to ticket.ended,
        "attention" to ticket.attention?.let{merge(it.toJson(),obj("question" to markdown(it.question)))},
        "assignments" to ticket.assignments.size,"inputs" to ticket.inputs.size,"undelivered" to ticket.undelivered.size,
        "deliveryError" to attribute(ticket.delivery?.error),"sessionId" to if(ticket.assignments.any{it.startedAt!=null})workerSessionId(ticket.id) else "",
        "directory" to attribute(ticket.execution?.directory),"summary" to latestReport(ticket)?.summary.orEmpty(),
        "createdAt" to ticket.createdAt,"updatedAt" to ticket.updatedAt),stage.toJson())
}
private fun threadUrl(store:Store,thread:AgentThread)=attribute(thread.meta["url"])?:store.read.firstTrigger(thread.key)?.url
fun threadTitle(store:Store,thread:AgentThread):String = attribute(thread.meta["label"])?:(
    store.read.firstTrigger(thread.key,true)?:store.read.firstTrigger(thread.key))?.let{preview(it.text,80)}?:thread.key
fun threadFacts(store:Store,thread:AgentThread)=obj("key" to thread.key,"source" to thread.ref.source,"title" to threadTitle(store,thread),
    "url" to threadUrl(store,thread),"facts" to (thread.meta["facts"]?:emptyMap<String,Any>()))
fun ticketLine(view:ViewSnapshot,ticket:Ticket)=merge(ticketSummary(ticket),obj("threads" to view.threadsOf(ticket.id).map{threadFacts(view.store,it)}))
fun threadSummary(view:ViewSnapshot,thread:AgentThread):JSONObject {
    val store=view.store
    val tickets=thread.subscriptions.map{id->val ticket=store.tickets.get(id);obj("id" to id,"title" to (ticket?.title?:id),
        "state" to if(ticket==null)"unknown" else if(liveTicket(ticket))"open" else "ended")}
    val pending=awaitingEval(store,view.owners,thread).size
    val stage=when {attribute(thread.meta["pollError"])!=null->"error";thread.evaluating!=null->"evaluating";pending>0->"queued";
        tickets.any{it.getString("state")=="open"}->"subscribed";tickets.isNotEmpty()->"dormant";else->"unsubscribed"}
    val latest=store.read.threadTriggers(thread.key,1).firstOrNull()?.let{obj("actor" to view.actor(it.actor,it.human),
        "human" to it.human,"at" to it.at,"preview" to preview(it.text,120))}
    return obj("key" to thread.key,"source" to thread.ref.source,"title" to threadTitle(store,thread),"stage" to stage,"latest" to latest,
        "lastAt" to (thread.lastAt?:thread.createdAt),"createdAt" to thread.createdAt,"subscriptions" to thread.subscriptions.size,
        "tickets" to tickets,"evaluating" to thread.evaluating?.let{obj("id" to it.id,"strength" to it.strength,"triggers" to it.triggerIds.size,
            "startedAt" to it.startedAt,"deadline" to it.deadline)},"pending" to pending,"pollError" to attribute(thread.meta["pollError"]),
        "url" to threadUrl(store,thread),"facts" to (thread.meta["facts"]?:emptyMap<String,Any>()))
}
fun channelLink(host:ViewHost,channel:ChannelRef):JSONObject {
    val link=host.links(channel)
    return obj("source" to channel.source,"url" to (link.triggerId?.let(host.store.triggers::get)?.url?.takeIf(String::isNotEmpty)?:link.url),"label" to link.label)
}
private fun audit(decision:Decision):JSONObject {
    val raw=decision.audit.orEmpty();val result=JSONObject()
    (raw["would_accept"] as? Boolean)?.let{result.put("would_accept",it)}
    fun rows(key:String,assessment:Boolean) {
        val rows=raw[key] as? List<*>?:return
        if(rows.any{it !is Map<*,*>||it["rule_id"] !is String||it["reason"] !is String||assessment&&it["matched"] !is Boolean})return
        result.put(key,wire(rows.map { row->val m=row as Map<*,*>;obj("rule_id" to m["rule_id"],"reason" to m["reason"],
            "matched" to if(assessment)m["matched"] else null)}))
    }
    rows("rule_assessments",true);rows("matches",false)
    val direction=raw["direction"] as? Map<*,*>
    if(direction!=null&&direction["implementation_requested"] is Boolean&&direction["target_basis"] is String&&
        direction["requires_design_decision"] is Boolean&&direction["evidence"] is String)
        result.put("direction",obj(*listOf("implementation_requested","target_basis","requires_design_decision","evidence").map{it to direction[it]}.toTypedArray()))
    return result
}
private fun outcomeOf(decision:Decision)=if(decision.kind=="ignore"&&audit(decision).optBoolean("would_accept"))"wouldAccept" else decision.kind
fun decisionView(view:ViewSnapshot,decision:Decision):JSONObject {
    val store=view.store;val thread=store.threads.get(decision.threadKey);val audit=audit(decision)
    val rows=audit.optJSONArray("rule_assessments")?:audit.optJSONArray("matches")
    val judged=if(rows==null)emptyList() else (0 until rows.length()).map{rows.getJSONObject(it)}
    return obj("id" to decision.id,"kind" to decision.kind,"outcome" to outcomeOf(decision),"reason" to decision.reason,"at" to decision.at,
        "strength" to decision.strength,"ticketId" to decision.ticketId,"triggerIds" to decision.triggerIds,"thread" to decision.threadKey,
        "rules" to judged.map{merge(view.rule(it.getString("rule_id")),obj("matched" to it.optBoolean("matched",true),"reason" to it.getString("reason")))},
        "direction" to audit.optJSONObject("direction"),"threadTitle" to thread?.let{threadTitle(store,it)},
        "preview" to decision.triggerIds.mapNotNull{store.triggers.get(it)?.let{preview(it.text)}}.joinToString(" / "),
        "ticketTitle" to decision.ticketId?.let{store.tickets.get(it)?.title})
}
