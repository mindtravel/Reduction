package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Receipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ApiResponse
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ExecutorLoad
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SetupState
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SourcePolicyPresentation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SourcePresentation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ViewHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ViewSnapshot
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.basisFacts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.decisionList
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.droppedReplies
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.markdown
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.overview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.plain
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.policyHistory
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.readable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.search
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.settingsView
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.sourcesStatus
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.threadDetail
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.threadList
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ticketDetail
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ticketList
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.triggerView
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.TriggerDisposition
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.ChannelLink
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceSearch
import java.io.File
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Expected values were executed by the pinned TypeScript views against upstream SQLite, not produced by this port. */
@RunWith(Parameterized::class)
class SuperAgentManagementViewsTest(private val index:Int,private val scenario:String) {
    @get:Rule val folder=TemporaryFolder()
    @Test fun matchesPinnedUpstreamFromRealSqlite() {
        val fixture=ManagementReferenceFixture(folder.newFile("orchestrator.sqlite"),reference)
        fixture.use { host ->
            val case=cases[index];val args=case["args"] as List<*>
            fun string(i:Int)=args[i] as String
            fun int(i:Int)=(args[i] as Number).toInt()
            fun optional(i:Int)=args[i] as? String
            val value:Any?=when(case["name"]) {
                "trigger"->triggerView(ViewSnapshot(host),host.store.triggers.get(string(0))!!)
                "ticket"->ticketDetail(host,string(0))
                "tickets"->ticketList(host,string(0),int(1),int(2))
                "threads"->threadList(host,string(0),int(1),int(2))
                "thread"->threadDetail(host,string(0),optional(1),int(2),optional(3))
                "search"->search(host,string(0),mapOf("chat:room:f1" to "https://example.invalid/link/f1"))
                "decisions"->decisionList(host,(args[0] as List<*>).map{it as String},int(1),int(2),string(3))
                "sources"->sourcesStatus(host,health(args[0]),setup(args[1]))
                "overview"->{
                    val load=args[2] as Map<*,*>
                    overview(host,health(args[0]),string(1),ExecutorLoad((load["running"] as Number).toInt(),(load["queued"] as Number).toInt()))
                }
                "settings"->settingsView(host,health(args[0]),setup(args[1]),string(2))
                "history"->policyHistory(host,"v1")
                "dropped"->droppedReplies(host)
                "text"->string(0).let{mapOf("plain" to plain(it),"lines" to plain(it,true),"markdown" to markdown(it),"readable" to readable(it),"preview" to com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.preview(it))}
                "basis"->basisFacts(args[0] as NativeData,ViewSnapshot(host)::rule)
                else->error("Unknown reference operation")
            }
            val actual=PolicyJson.parse(ApiResponse(200,value).jsonText())
            val difference=managementDifference(case["expected"],actual)
            System.getProperty("superagent.management.evidence")?.let { target ->
                val directory=File(target).apply{mkdirs()}
                File(directory,"view-"+index.toString().padStart(2,'0')+".json").writeText(PolicyJson.stringify(
                    linkedMapOf("index" to index,"scenario" to scenario,"expected" to case["expected"],"actual" to actual,"difference" to difference)))
            }
            assertNull("Pinned upstream mismatch: "+scenario+"\n"+difference,difference)
        }
    }
    companion object {
        internal val reference:Map<String,Any?> = SuperAgentManagementViewsTest::class.java.getResourceAsStream("/superagent/management-reference.json")!!.use {
            @Suppress("UNCHECKED_CAST") (PolicyJson.parse(it.reader(Charsets.UTF_8).readText()) as Map<String,Any?>)
        }
        @Suppress("UNCHECKED_CAST") private val cases=reference.getValue("cases") as List<Map<String,Any?>>
        @JvmStatic @Parameterized.Parameters(name="{0}: {1}") fun parameters():List<Array<Any>> =
            cases.mapIndexed { index,case->arrayOf(index,case["name"].toString()+" "+PolicyJson.stringify(case["args"])) }
        @Suppress("UNCHECKED_CAST") private fun setup(raw:Any?):SetupState {
            val m=raw as Map<String,Any?>
            return SetupState(m["deployment"] as? NativeData,m["problem"] as? NativeData,m["feishuProblem"] as? NativeData)
        }
        private fun health(raw:Any?):Map<String,Health> = (raw as Map<*,*>).entries.associate { (name,value)->
            val m=value as Map<*,*>
            name as String to Health(m["state"] as String,m["detail"] as String,m["at"] as? String,m["code"] as? String,
                (m["values"] as? Map<*,*>)?.entries?.associate { it.key as String to it.value as String })
        }
    }
}

@Suppress("UNCHECKED_CAST")
internal class ManagementReferenceFixture(file:File,reference:Map<String,Any?>):ViewHost,AutoCloseable {
    override val store=Store(JdbcSqliteDatabase(file))
    override val sources=SourceRegistry(store::settings)
    private val seed=reference.getValue("seed") as Map<*,*>
    private val descriptor=seed["descriptor"] as Map<*,*>
    private val policy=descriptor["policy"] as Map<*,*>
    init {
        // Keep the oracle's ordered settings bytes: hashing is defined on JSON property order.
        (seed["kv"] as List<List<*>>).forEach{row->store.sql{it.execute("INSERT INTO kv(key,value) VALUES(?,?)",row[0],PolicyJson.stringify(row[1]))}}
        fun rows(name:String,save:(JSONObject)->Unit)=(seed[name] as List<Map<*,*>>).forEach{save(JSONObject(PolicyJson.stringify(it["value"])))}
        rows("trigger"){store.triggers.save(Trigger.fromJson(it))}
        (seed["disposition"] as List<Map<*,*>>).forEach{store.triggers.saveDisposition(it["key"] as String,TriggerDisposition.fromJson(JSONObject(PolicyJson.stringify(it["value"]))))}
        rows("thread"){store.threads.save(AgentThread.fromJson(it))}
        rows("ticket"){store.tickets.save(Ticket.fromJson(it))}
        rows("decision"){store.decisions.save(Decision.fromJson(it))}
        rows("outbox"){raw->
            val receipt=Receipt.fromJson(raw)
            store.receipts.add(receipt.message)
            if(receipt.dropped!=null)store.receipts.settle(receipt.message,receipt.dropped!!.reason,receipt.dropped!!.at)
        }
        sources.register(SourceKind("chat",localized(descriptor["title"]),localized(descriptor["description"]),
            parseConfig={value->mapOf("room" to (value["room"]?:"main"))},
            health=(descriptor["health"] as List<String>),fields=descriptor["fields"] as List<NativeData>,
            parsePolicy={value->linkedMapOf("allowed" to (value["allowed"]?:emptyList<Any>()),"bots" to (value["bots"]?:emptyList<Any>()))},
            find={query->if(query=="#room")SourceSearch(listOf("chat:room"),listOf("needle")) else SourceSearch()}))
    }
    override fun now()=Instant.parse(seed["at"] as String)
    override fun links(channel:ChannelRef)=ChannelLink("https://example.invalid/"+channel.thread,Localized("对话","Conversation"),channel.address["trigger"])
    @Suppress("UNCHECKED_CAST") override fun sourcePresentation(id:String):SourcePresentation? {
        if(id!="chat")return null
        val unnamed=policy["unnamed"] as Map<*,*>
        return SourcePresentation(SourcePolicyPresentation(policy["fields"] as List<NativeData>,policy["explicit"]!!,
            unnamedPerson=localized(unnamed["person"]),unnamedBot=localized(unnamed["bot"])))
    }
    private fun localized(value:Any?)=(value as Map<*,*>).let{Localized(it["zh"] as String,it["en"] as String)}
    override fun close()=store.close()
}

/** Full structural comparison: object member order is irrelevant; arrays, missing members and explicit null are not. */
internal fun managementDifference(expected:Any?,actual:Any?,path:String="$"):String? {
    if(expected is Map<*,*> && actual is Map<*,*>) {
        if(expected.keys!=actual.keys)return path+": keys expected "+expected.keys+" but were "+actual.keys
        for(key in expected.keys) managementDifference(expected[key],actual[key],path+"."+key)?.let{return it}
        return null
    }
    if(expected is List<*> && actual is List<*>) {
        if(expected.size!=actual.size)return path+": size expected "+expected.size+" but was "+actual.size
        for(i in expected.indices) managementDifference(expected[i],actual[i],path+"["+i+"]")?.let{return it}
        return null
    }
    if(expected is Number && actual is Number && expected.toDouble()==actual.toDouble())return null
    return if(expected==actual)null else path+": expected "+expected+" but was "+actual
}
