/* Kotlin port of pinned app/views/threads.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.TimelinePlace
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import java.util.Locale
import org.json.JSONObject

fun threadList(host:ViewHost,filter:String,offset:Int,limit:Int):JSONObject {
    val store=host.store;val view=ViewSnapshot(host);val since=dayAgo(host)
    val open=store.tickets.open().map{it.id}.toSet()
    fun lastAt(thread:AgentThread)=thread.lastAt?:thread.createdAt
    val candidates=when(filter){"subscribed"->store.read.subscribedThreads();"evaluating"->store.threads.active();else->store.threads.list()}
    val rows=candidates.filter { thread->when(filter) {
        "recent"->lastAt(thread)>=since;"all"->true;"subscribed"->thread.subscriptions.any{it in open}
        else->thread.evaluating!=null||awaitingEval(store,view.owners,thread).isNotEmpty()
    }}.sortedByDescending(::lastAt)
    return page(rows,offset,limit).put("items",wire(rows.drop(offset).take(limit).map{threadSummary(view,it)}))
}
fun threadDetail(host:ViewHost,key:String,before:String?,limit:Int,around:String?=null):JSONObject? {
    val store=host.store;val thread=store.threads.get(key)?:return null;val view=ViewSnapshot(host)
    val target=around?.takeIf(String::isNotEmpty)?.let(store.triggers::get)
    val cursor=before?.split('|')
    val triggers=if(target!=null)store.read.threadTriggers(key,limit+1,TimelinePlace(target.at,target.id),true)
        else store.read.threadTriggers(key,limit+1,before?.takeIf(String::isNotEmpty)?.let{TimelinePlace(cursor?.getOrNull(0).orEmpty(),cursor?.getOrNull(1).orEmpty())})
    val decisions=store.decisions.byThread(key)
    val more=triggers.size>limit;val shown=if(more)triggers.drop(1) else triggers
    val first=store.read.firstTrigger(key)
    val url=attribute(thread.meta["url"])?:first?.url?:first?.channel?.let{channelLink(view,it).getString("url")}
    return merge(threadSummary(view,thread),obj("url" to url,"context" to thread.context.orEmpty(),
        "correlated" to thread.correlated.map{other->obj("key" to other,"title" to (store.threads.get(other)?.let{threadTitle(store,it)}?:other))},
        "tickets" to thread.subscriptions.mapNotNull{store.tickets.get(it)?.let{ticketLine(view,it)}},
        "decisions" to decisions.reversed().map{decisionView(view,it)},"timeline" to shown.map{triggerView(view,it,decisions)},
        "earlier" to if(more)shown.first().let{it.at+"|"+it.id} else JSONObject.NULL))
}
fun search(host:ViewHost,query:String,links:Map<String,String>):JSONObject {
    val value=query.trim()
    if(value.isEmpty())return obj("tickets" to emptyList<Any>(),"items" to emptyList<Any>(),"threads" to emptyList<Any>())
    val store=host.store;val view=ViewSnapshot(host);val named=host.sources.find(value)
    val terms=linkedSetOf(value).apply{addAll(named.terms);links.filterValues{it==value}.keys.forEach{add(it.substringAfterLast(':'))}}
    val found=linkedMapOf<String,Trigger>()
    terms.forEach{term->store.read.search(term).forEach{found[it.id]=it}}
    val threads=named.threads.mapNotNull{store.threads.get(it)?.let{threadSummary(view,it)}}
    val lower=value.lowercase(Locale.ROOT)
    val tickets=store.tickets.list().filter { ticket->
        (ticket.follows.orEmpty().map{it.thread}+view.threadsOf(ticket.id).map{it.key}).any{it in named.threads} ||
            ticket.title.lowercase(Locale.ROOT).contains(lower)
    }.sortedByDescending{it.updatedAt}.take(10).map(::ticketSummary)
    val shownThreads=threads.map{it.getString("key")}.toSet()
    val items=found.values.filter{it.human||threadKey(it.threads.first()) !in shownThreads}.sortedByDescending{it.at}.take(20).map{trigger->
        val home=store.threads.get(threadKey(trigger.threads.first()))
        triggerView(view,trigger).apply {
            remove("text")
            if(home!=null)put("threadTitle",threadTitle(store,home)) else put("filtered",wire(store.triggers.disposition(trigger.id)?.filtered?:""))
        }
    }
    return obj("tickets" to tickets,"items" to items,"threads" to threads)
}
fun decisionList(host:ViewHost,kinds:List<String>,offset:Int,limit:Int,since:String=""):JSONObject {
    val result=host.store.read.decisions(kinds,since,offset,limit);val view=ViewSnapshot(host)
    return obj("items" to result.items.map{decisionView(view,it)},"next_offset" to if(result.more)offset+limit else JSONObject.NULL)
}
