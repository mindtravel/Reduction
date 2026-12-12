/* Kotlin port of pinned app/views/sources.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.RegisteredInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import org.json.JSONObject

fun sourceHealth(sources:SourceRegistry,instance:RegisteredInstance,health:Map<String,Health>):JSONObject {
    val kind=sources.kind(instance.kind)
    val parts=kind?.health.orEmpty().map{name->
        val entry=health[name]?.takeUnless{instance.enabled&&it.code=="sourceOff"}?:Health("starting","")
        merge(obj("name" to name),wire(entry) as JSONObject)
    }
    return obj("id" to instance.id,"title" to (kind?.title?:Localized(instance.id,instance.id)),"health" to parts)
}
fun problemOf(id:String,setup:SetupState)=listOfNotNull(setup.problem,setup.feishuProblem).firstOrNull{it["place"]==id}
fun sourcesStatus(host:ViewHost,health:Map<String,Health>,setup:SetupState):List<JSONObject> {
    val store=host.store;val view=ViewSnapshot(host);val since=dayAgo(host);val stats=store.read.triggerStats(since)
    val dropped=droppedReplies(host)
    return host.sources.instances().map{instance->
        val named=sourceHealth(host.sources,instance,health);val parts=named.getJSONArray("health")
        val states=(0 until parts.length()).map{parts.getJSONObject(it).getString("state")}
        val problem=problemOf(instance.id,setup)
        val state=when {!instance.installed->"missing";!instance.enabled->"off";problem!=null||"error" in states->"error";
            setup.problem!=null->"setup";"starting" in states->"starting";"paused" in states->"paused";else->"ready"}
        val stat=stats[instance.id]
        val filtered=store.read.triggers(instance.id,true,0,5).items.filter{it.at>=since}.map{trigger->
            obj("id" to trigger.id,"at" to trigger.at,"actor" to view.actor(trigger.actor,trigger.human),
                "preview" to preview(trigger.text,120),"reason" to store.triggers.disposition(trigger.id)?.filtered)}
        merge(named,obj("installed" to instance.installed,"enabled" to instance.enabled,"state" to state,"problem" to problem,
            "stats" to obj("received" to (stat?.received?:0),"filtered" to (stat?.filtered?:0),"lastAt" to stat?.lastAt.orEmpty()),
            "filtered" to filtered,"dropped" to dropped.filter{it.getJSONObject("channel").getString("source")==instance.id}))
    }
}
fun droppedReplies(host:ViewHost):List<JSONObject> {
    val store=host.store
    return store.read.droppedReplies(store.read.droppedSince(dayAgo(host)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).map{item->
        val message=item.message;val ticket=message.ticketId?.let(store.tickets::get);val link=host.links(message.channel)
        val home=link.triggerId?.let(store.triggers::get)?.threads?.firstOrNull()
        val thread=home?.let(::threadKey)?:message.channel.thread.takeIf{store.threads.get(it)!=null}
        obj("id" to message.id,"kind" to message.kind,"channel" to message.channel,"preview" to preview(message.text),
            "dropped" to item.dropped?.let{obj("at" to it.at,"reason" to it.reason)},
            "ticket" to ticket?.let{obj("id" to it.id,"title" to it.title)},"thread" to thread)
    }
}
