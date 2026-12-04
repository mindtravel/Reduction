/* Kotlin port of pinned app/views/overview.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.reasonText
import com.mindtravel.reduction.plugin.harness.superagent.core.ticketStage
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.anyoneAllowed
import java.time.Instant
import org.json.JSONObject

private fun unjudged(store:Store,since:String):List<Pair<AgentThread,Decision>> {
    val seen=mutableSetOf<String>();val owners=ownersOf(store)
    return store.read.decisionsOfKinds(listOf("unavailable"),200).filter{it.at>=since}.mapNotNull{decision->
        if(!seen.add(decision.threadKey))return@mapNotNull null
        val thread=store.threads.get(decision.threadKey)?:return@mapNotNull null
        if(thread.evaluating!=null||awaitingEval(store,owners,thread).isNotEmpty()||decision.dismissed==true||
            store.decisions.byThread(thread.key).lastOrNull()?.id!=decision.id)null else thread to decision
    }
}
fun evalsHealth(store:Store,now:Instant=Instant.now()):Health {
    val open=unjudged(store,instantTime(now.minusSeconds(3600)))
    if(open.isEmpty())return Health("ready","No unavailable Eval in the last hour")
    val latest=open.first().second
    return Health("error",open.size.toString()+" Eval(s) unavailable in the last hour without a later judgement; the latest on "+
        latest.threadKey+": "+reasonText(latest.reason),latest.at)
}
fun overview(host:ViewHost,health:Map<String,Health>,policyVersionValue:String,load:ExecutorLoad,setup:NativeData?=null):JSONObject {
    val store=host.store;val sources=host.sources;val view=ViewSnapshot(host);val settings=store.settings()
    val now=instantTime(host.now());val since=dayAgo(host)
    val evaluating=store.threads.active().filter{it.evaluating!=null};val instances=sources.instances()
    val running=instances.filter{it.enabled&&it.installed}.map{sourceHealth(sources,it,health)}
    val sourceParts=instances.flatMap{sources.kind(it.kind)?.health.orEmpty()}.toSet()
    val problems=mutableListOf<JSONObject>()
    setup?.let{problems+=merge(obj("kind" to "setup"),wire(it) as JSONObject)}
    if(running.isEmpty())problems+=obj("kind" to "no-source")
    if(!anyoneAllowed(settings))problems+=obj("kind" to "no-allowed")
    for(source in running)for(index in 0 until source.getJSONArray("health").length()) {
        val entry=source.getJSONArray("health").getJSONObject(index)
        if(entry.getString("state")=="error")problems+=obj("kind" to "source-error","source" to obj("id" to source.getString("id"),
            "title" to source.getJSONObject("title"),"health" to entry))
    }
    if(settings.paused)problems+=obj("kind" to "executor-paused")
    health.filter{(name,item)->item.state=="error"&&name !in sourceParts&&!name.startsWith("sync:")&&name!="evals"}
        .forEach{(name,item)->problems+=obj("kind" to "runtime-error","name" to name,"detail" to item.detail)}
    evaluating.filter{it.evaluating!!.deadline<now}.forEach{problems+=obj("kind" to "eval-overdue","thread" to threadSummary(view,it))}
    unjudged(store,since).forEach{(thread,decision)->problems+=obj("kind" to "eval-unavailable","decisionId" to decision.id,
        "thread" to threadSummary(view,thread),"reason" to decision.reason,"triggerId" to decision.triggerIds.firstOrNull().orEmpty())}
    store.read.failingReplies().forEach{item->val message=item.receipt.message
        problems+=obj("kind" to "outgoing","outgoing" to obj("id" to message.id,"channel" to message.channel,
            "text" to preview(message.text),"attempts" to item.attempts,"error" to item.error))}
    val open=store.tickets.open().sortedByDescending{it.updatedAt}
    val stats=store.read.triggerStats(since).values;val received=stats.sumOf{it.received};val filtered=stats.sumOf{it.filtered}
    val judgement=store.read.flow(since)
    return obj("problems" to problems,"person" to open.filter{ticketStage(it).stage=="person"}.map{ticketRow(view,it)},
        "executor" to merge(load.toJson(),obj("maxWorkers" to settings.executor.maxWorkers,"idle" to open.count{ticketStage(it).stage=="idle"})),
        "flow" to obj("received" to received,"filtered" to filtered,"triggers" to received-filtered,"judged" to judgement.judged,
            "accepted" to judgement.accepted,"evaluating" to evaluating.size,"dropped" to store.read.droppedSince(since)),
        "policyVersion" to policyVersionValue)
}
