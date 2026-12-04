package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Flow
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.TimelinePlace
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.TriggerStats
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.TriggerDisposition
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SuperAgentStoreReadTest {
    @get:Rule val directory=TemporaryFolder()
    private fun store()=Store(JdbcSqliteDatabase(File(directory.root,"db")))
    private fun at(second: Int)="2026-11-30T00:00:"+second.toString().padStart(2,'0')+".000Z"
    private fun trigger(id: String, second: Int, source: String="chat", thread: String="main", human: Boolean=true,
                        text: String=id, meta: NativeData=emptyMap()) =
        Trigger(id,source,listOf(ThreadRef(source,thread)),ActorRef(source,"user"),human,at(second),text,meta)
    private fun decision(id: String, triggers: List<String>, kind: String="accept") =
        Decision(id,id,"chat:main",triggers,"v1",at(5),kind,listOf(Reason("said")),"explicit")
    @Test fun recentArrivalOrderAndTriggerTimelineAreDifferentAndReindexingIsAtomic() = store().use { s ->
        s.triggers.save(trigger("a",3)); s.triggers.save(trigger("b",1))
        assertEquals(listOf("b","a"),s.read.recentTriggers().map { it.id })
        assertEquals(listOf("a","b"),s.read.triggers().items.map { it.id })
        s.triggers.save(trigger("a",3,thread="side",text="changed"))
        assertEquals(listOf("b","a"),s.read.recentTriggers().map { it.id })
        assertEquals(listOf("b"),s.read.threadTriggers("chat:main").map { it.id })
        assertEquals("changed",s.read.threadTriggers("chat:side").single().text)
    }
    @Test fun boundedTimelineUsesTimestampAndIdAndCanIncludeItsCursor() = store().use { s ->
        for(id in listOf("a","b","c"))s.triggers.save(trigger(id,1))
        val cursor=TimelinePlace(at(1),"b")
        assertEquals(listOf("a"),s.read.threadTriggers("chat:main",before=cursor).map { it.id })
        assertEquals(listOf("a","b"),s.read.threadTriggers("chat:main",before=cursor,through=true).map { it.id })
        assertEquals(listOf("b","c"),s.read.threadTriggers("chat:main",limit=2).map { it.id })
        assertEquals(listOf("c","b"),s.read.threadPage("chat:main",0,2).map { it.id })
    }
    @Test fun neighboursSkipCiAndTheFirstHumanQuerySkipsBots() = store().use { s ->
        s.triggers.save(trigger("bot",0,human=false))
        s.triggers.save(trigger("human",1))
        s.triggers.save(trigger("ci",2,meta=mapOf("ci" to true)))
        s.triggers.save(trigger("later",3))
        assertEquals("bot",s.read.firstTrigger("chat:main")!!.id)
        assertEquals("human",s.read.firstTrigger("chat:main",true)!!.id)
        val neighbours=s.read.neighbours("chat:main",at(2),"middle")
        assertEquals("human",neighbours.before!!.id);assertEquals("later",neighbours.after!!.id)
    }
    @Test fun flowCountsDistinctDecisionsAndSourceFilteringUsesTheArrivalWindow() = store().use { s ->
        s.triggers.save(trigger("old",0));s.triggers.save(trigger("a",2));s.triggers.save(trigger("b",3))
        s.triggers.save(trigger("filtered",4,source="other"))
        s.triggers.saveDisposition("filtered",TriggerDisposition(mutableListOf(),at(4),filtered=Reason("disabled")))
        s.decisions.save(decision("d1",listOf("a","b")))
        s.decisions.save(decision("d2",listOf("filtered"),"ignore"))
        assertEquals(Flow(2,1),s.read.flow(at(1)))
        assertEquals(TriggerStats(2,0,at(3)),s.read.triggerStats(at(1))["chat"])
        assertEquals(TriggerStats(1,1,at(4)),s.read.triggerStats(at(1))["other"])
    }
    @Test fun sourceAndDecisionPagesReportWhetherMoreRowsExist() = store().use { s ->
        for(i in 1..3){s.triggers.save(trigger("t$i",i));s.decisions.save(decision("d$i",listOf("t$i"),if(i==1)"ignore" else "accept"))}
        val page=s.read.triggers(source="chat",limit=2)
        assertTrue(page.more);assertEquals(listOf("t3","t2"),page.items.map { it.id })
        val decisions=s.read.decisions(listOf("accept"),at(2),0,1)
        assertTrue(decisions.more);assertEquals("d3",decisions.items.single().id)
        assertEquals(listOf("d2"),s.read.recentDecisions(1,1).map { it.id })
        assertEquals(listOf("d1"),s.read.decisionsOfKinds(listOf("ignore")).map { it.id })
    }
    @Test fun searchEscapesSqlWildcardsAndAlsoFindsNativeMessageIds() = store().use { s ->
        s.triggers.save(trigger("a",1,text="literal %_\\ value"))
        s.triggers.save(trigger("b",2,text="ordinary value",meta=mapOf("messageId" to "native-message")))
        assertEquals(listOf("a"),s.read.search("%_\\").map { it.id })
        assertEquals(listOf("b"),s.read.search("native-message").map { it.id })
    }
    @Test fun receiptViewsDistinguishFailuresAndPermanentDrops() = store().use { s ->
        fun message(id:String)=OutboundMessage(id,ChannelRef("chat","main",emptyMap()),id,"reply","ticket")
        s.receipts.add(message("failing"));s.receipts.add(message("gone"));s.receipts.add(message("ignored"))
        s.sql { it.execute("INSERT INTO effect(kind,key,value,seq,attempts,error,due,since) VALUES('reply','failing','{}',1,3,'offline',0,?)",at(0)) }
        s.receipts.settle(message("gone"),"channelGone",at(1));s.receipts.settle(message("ignored"),"channelIgnored",at(2))
        assertEquals(3L,s.read.failingReplies().single().attempts)
        assertEquals("offline",s.read.failingReplies().single().error)
        assertEquals(listOf("ignored","gone"),s.read.droppedReplies().map { it.message.id })
        assertEquals(1L,s.read.droppedSince(at(2)))
    }
    @Test fun subscribedThreadQueriesUseOnlyCurrentSubscriptions() = store().use { s ->
        s.threads.save(AgentThread("chat:a",ThreadRef("chat","a"),at(0),subscriptions=mutableListOf("t")))
        s.threads.save(AgentThread("other:b",ThreadRef("other","b"),at(0),subscriptions=mutableListOf("t")))
        s.threads.save(AgentThread("chat:empty",ThreadRef("chat","empty"),at(0)))
        assertEquals(listOf("chat:a","other:b"),s.read.subscribedThreads().map { it.key })
        assertEquals(listOf("chat:a"),s.read.subscribedThreads("chat").map { it.key })
    }
}
