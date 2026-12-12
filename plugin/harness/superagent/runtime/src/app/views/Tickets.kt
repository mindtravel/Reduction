/* Kotlin port of pinned app/views/tickets.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.ticketStage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import org.json.JSONObject

data class ExecutorLoad(val running:Int,val queued:Int) {
    fun toJson()=obj("running" to running,"queued" to queued)
}
fun basisFacts(basis:NativeData,rule:(String)->JSONObject):JSONObject {
    val facts=mutableListOf<JSONObject>();val via=basis["via"]
    attribute(basis["sender"])?.let{facts+=obj("name" to "sender","value" to it)}
    if(via=="bot")facts+=obj("name" to "bot")
    if(via!="followup")attribute(basis["addressed"])?.let{facts+=obj("name" to "addressed","value" to it)}
    if(via=="followup"&&attribute(basis["authority"])==null)facts+=obj("name" to "followup")
    if(via=="admission")facts+=obj("name" to "admission","value" to basis["cell"])
    val observation=if(via in listOf("admission","listed","bot"))basis["observation"] as? Map<*,*> else null
    if(observation!=null&&via!="bot")facts+=obj("name" to "observation")
    attribute(observation?.get("mode"))?.let{facts+=obj("name" to "mode","value" to it)}
    (basis["rules"] as? List<*>)?.takeIf{it.isNotEmpty()}?.let{facts+=obj("name" to "rules","value" to it.map{rule(it as String)})}
    val authority=if(via in listOf("followup","listed"))attribute(basis["authority"]) else null
    if(authority!=null)facts+=obj("name" to "legacyAuthority","value" to authority)
    return obj("facts" to facts,"legacy" to (authority!=null))
}
fun ticketList(host:ViewHost,stage:String,offset:Int,limit:Int):JSONObject {
    val view=ViewSnapshot(host)
    val tickets=(if(stage=="ended")host.store.tickets.list() else host.store.tickets.open())
        .filter{if(stage=="open")liveTicket(it) else ticketStage(it).stage==stage}.sortedByDescending{it.updatedAt}
    return page(tickets,offset,limit).put("items",wire(tickets.drop(offset).take(limit).map{ticketRow(view,it)}))
}
fun ticketRow(view:ViewSnapshot,ticket:Ticket):JSONObject {
    val line=ticketLine(view,ticket)
    if(line.getString("stage")=="person")ticket.channels.firstOrNull()?.let{line.put("reply",channelLink(view,it))}
    return line
}
fun executorLoad(store:Store,running:Int)=ExecutorLoad(running,store.tickets.open().count{ticketStage(it).let{s->s.stage=="working"&&s.action=="queued"}})
fun ticketDetail(host:ViewHost,id:String):JSONObject? {
    val store=host.store;val ticket=store.tickets.get(id)?:return null
    val view=ViewSnapshot(host);val stage=ticketStage(ticket).stage
    val decision=store.decisions.get(ticket.decisionId)
    val inputs=ticket.inputs.reversed().map{value->
        val trigger=if(value.kind=="trigger")value.triggerId?.let(store.triggers::get) else null
        val handback=trigger?.let{store.triggers.disposition(it.id)?.handbacks?.find{it.ticketId==id}}
        val shown=trigger?.let{obj("id" to it.id,"actor" to view.actor(it.actor,it.human),"human" to it.human,
            "preview" to preview(it.text),"thread" to threadKey(it.threads.first()),
            "handback" to handback?.let{h->obj("reason" to h.reason,"at" to h.at)})}
        merge(value.toJson(),obj("text" to value.text?.takeIf{value.kind in listOf("text","note")&&it.isNotEmpty()}?.let(::markdown),
            "delivered" to (value.id !in ticket.undelivered),"trigger" to shown))
    }
    return merge(ticketLine(view,ticket),obj(
        "mandate" to merge(ticket.mandate.toJson(),obj("actor" to view.actor(ticket.mandate.actor,ticket.mandate.basis["via"]!="bot"))),
        "basis" to basisFacts(ticket.mandate.basis,view::rule),"paused" to store.settings().paused,
        "channels" to ticket.channels.map{channelLink(view,it)},"decision" to decision?.let{decisionView(view,it)},
        "assignments" to ticket.assignments.map { assignment->merge(assignment.toJson(),obj(
            "ref" to assignment.startedAt?.let{workerSessionId(ticket.id)},
            "turnEndedAt" to assignment.report?.takeIf{assignment.state=="running"&&it.state!="progress"&&stage!="working"}?.at)) },
        "inputs" to inputs,"threads" to view.threadsOf(id).map{thread->
            merge(threadSummary(view,thread),obj("context" to true.takeIf{thread.context?.contains(id)==true}))}))
}
