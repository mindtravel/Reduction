package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RESOURCE_DESCRIPTORS
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceFeishuRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelProvider
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourcePromptStatus
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceSessionRevision
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimePrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeResourceHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeResources
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettingsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeTextCache
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInParts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.defaultPrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.resourceGrammar
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Attention
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Follow
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.Report
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketInput
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.TriggerDisposition
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.inputResource
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.until
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.array
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class SuperAgentResourcesTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun fixture(name:String="resources") = ResourceFixture(File(temporary.root,name))
    @Test fun grammarPreservesEveryUpstreamResourceAndWorkerSubset() {
        val names=listOf("tickets","triggers","threads","thread/<key>","decisions","decision/<id>","ticket/<id>",
            "ticket/<id>/assignment","ticket/<id>/assignments","ticket/<id>/inputs","ticket/<id>/result","ticket/<id>/report/<id>",
            "ticket/<id>/transcript","ticket/<id>/message/<n>","ticket/<id>/input/<id>","trigger/<id>","settings","settings/<block>",
            "prompts","prompts/<revision>","prompts/defaults","prompt-preview/<id>","models","models/<provider>","feishu/<trigger-id>/…","github/…")
        assertEquals(names,RESOURCE_DESCRIPTORS.map{it.name});assertEquals(14,RESOURCE_DESCRIPTORS.count{it.executor})
        for(resource in RESOURCE_DESCRIPTORS) {
            assertTrue(resourceGrammar(false).contains(resource.name+": "+resource.holds))
            assertEquals(resource.executor,resourceGrammar(true).contains(resource.name+": "))
        }
        System.getProperty("resourcesOracle")?.let { filename ->
            val expected=JSONArray(File(filename).readText())
            assertEquals(RESOURCE_DESCRIPTORS.size,expected.length())
            for(index in 0 until expected.length()) {
                val item=expected.getJSONObject(index);val actual=RESOURCE_DESCRIPTORS[index]
                assertEquals(item.getString("name"),actual.name);assertEquals(item.getString("holds"),actual.holds)
                assertEquals(item.optBoolean("executor"),actual.executor)
            }
        }
    }
    @Test fun actualStoreListsAreBoundedAndLongOffsetsNeverWrap():Unit = fixture().use { h->
        h.write {
            for(n in 0 until 55) {
                val trigger=h.trigger("g"+n,at=n.toString().padStart(3,'0'));h.store.triggers.save(trigger)
                h.store.tickets.save(h.ticket("t"+n,trigger))
                h.store.decisions.save(h.decision("d"+n,trigger,"t"+n))
            }
        }
        val tickets=h.read("tickets",limit=8000);assertEquals(50,tickets.getJSONArray("items").length());assertEquals(50L,tickets.getLong("next_offset"))
        assertEquals("t54",tickets.getJSONArray("items").getJSONObject(0).getString("ticket_id"))
        assertEquals(5,h.read("tickets",offset=50).getJSONArray("items").length())
        for(name in listOf("tickets","triggers","decisions")) {
            val page=h.read(name,offset=Long.MAX_VALUE);assertEquals(0,page.getJSONArray("items").length());assertTrue(page.isNull("next_offset"))
        }
        assertEquals("g54",h.read("triggers",limit=1).getJSONArray("items").getJSONObject(0).getString("trigger_id"))
        val decision=h.read("decision/d1");assertFalse(decision.getJSONObject("mandate").has("policyVersion"))
        assertEquals("scope",decision.getJSONObject("mandate").getString("scope"))
        h.proof("lists",JSONObject().put("tickets",tickets).put("largeOffset",h.read("triggers",offset=Long.MAX_VALUE)))
    }
    @Test fun ownTicketKeepsAllAssignmentAndInputResourcesWhileRedactingDecisionIds():Unit = fixture().use { h->
        val source=h.trigger("origin");val own=h.ticket("own",source)
        own.assignments.clear();for(n in 1..7)own.assignments.add(Assignment("a"+n,if(n==7)"running" else "ended","at"+n,report=Report("progress","report "+n+" "+ "evidence ".repeat(180),"at"+n)))
        own.inputs.clear();for(n in 0..23)own.inputs.add(TicketInput("text:"+n,"text","at"+n,text=if(n==23)"long ".repeat(40) else "note "+n))
        own.inputs.add(TicketInput("reopen","reopen","at24",decisionId="private-decision"))
        own.undelivered.add("text:23")
        h.write {h.store.triggers.save(source);h.store.tickets.save(own);h.store.tickets.save(h.ticket("other",h.trigger("other-origin")));h.worker("own")}
        val full=h.read("ticket/own",ticketId="own")
        assertFalse(full.has("decision_id"));assertEquals(3,full.getJSONObject("assignments").getJSONArray("items").length())
        assertEquals(10,full.getJSONObject("inputs").getJSONArray("items").length())
        assertFalse(full.toString().contains("private-decision"));assertEquals("execution assignment",h.read("task/own/assignment",ticketId="own").getString("text"))
        assertEquals(listOf("a4","a3","a2"),strings(h.read("ticket/own/assignments",offset=3,ticketId="own").getJSONArray("items"),"id"))
        assertTrue(h.read("ticket/own/assignments",offset=6,ticketId="own").isNull("next_offset"))
        assertEquals("long ".repeat(40),h.read("ticket/own/input/text:23",ticketId="own").getString("text"))
        assertEquals(h.read("ticket/own/input/text:23",ticketId="own").getString("text"),h.read(inputResource("own","text:23"),ticketId="own").getString("text"))
        assertTrue(h.read("ticket/own/report/a1",ticketId="own").getString("text").startsWith("report 1 "))
        assertTrue(h.read("ticket/own/result",ticketId="own").getString("text").startsWith("report 7 "))
        assertContains(h.failure("ticket/other",ticketId="own"),"does not belong")
        for(name in listOf("tickets","triggers","threads","decisions","decision/d","settings","settings/eval","prompts","models","models/p","prompt-preview/x"))
            assertContains(h.failure(name,ticketId="own"),"belongs to the main Session")
        h.proof("own-ticket",full)
    }
    @Test fun subscribedAndFollowedThreadsAreReadableWithoutOtherTicketsOrDecisions():Unit = fixture().use { h->
        val origin=h.trigger("origin");val own=h.ticket("own",origin)
        own.follows=mutableListOf(Follow("github:9",true))
        h.write {
            h.store.triggers.save(origin);h.store.tickets.save(own);h.worker("own")
            h.store.tickets.save(h.ticket("other",origin))
            h.store.threads.save(AgentThread("feishu:chat:root",ThreadRef("feishu","chat:root"),"001",
                subscriptions=mutableListOf("own","other"),context=mutableListOf("own"),meta=mapOf("label" to "Shared","pollError" to "poll failed")))
            h.store.threads.save(AgentThread("github:9",ThreadRef("github","9"),"002"))
            for(n in 0..6)h.store.decisions.save(h.decision("secret"+n,origin,"other"))
        }
        val shared=h.read("thread/feishu:chat:root",ticketId="own")
        assertEquals("Shared",shared.getString("label"));assertFalse(shared.has("tickets"));assertFalse(shared.has("decisions"))
        assertEquals(1,shared.getJSONArray("items").length());assertFalse(shared.toString().contains("other"));assertFalse(shared.toString().contains("secret"))
        assertEquals(5,h.read("thread/feishu:chat:root").getJSONArray("decisions").length())
        assertEquals("github:9",h.read("thread/github:9",ticketId="own").getString("thread"))
        assertContains(h.failure("thread/github:missing",ticketId="own"),"Unknown or inaccessible")
        val threads=h.read("ticket/own",ticketId="own").getJSONArray("threads")
        assertTrue(threads.toString().contains("\"context\":true"));assertTrue(threads.toString().contains("\"bound\":true"))
        h.proof("thread-worker",shared)
    }
    @Test fun triggerVisibilityUsesOriginBatchDeliveryAndFollowAndRedactsUnreachableNeighbours():Unit = fixture().use { h->
        val before=h.trigger(key("feishu","parent"),at="001",message="parent")
        val current=h.trigger("origin",at="002",extra=mapOf("parentId" to "parent"))
        val after=h.trigger("after",at="003")
        val batch=h.trigger("batch",thread="elsewhere",at="004")
        val delivered=h.trigger("delivered",thread="elsewhere",at="005")
        val following=h.trigger("followed",thread="followed",at="006")
        val own=h.ticket("own",current).copy(origin=Origin(current.id,listOf(current.id,batch.id)),
            inputs=mutableListOf(TicketInput("delivery","trigger","005",triggerId=delivered.id)),
            follows=mutableListOf(Follow("feishu:followed",false)))
        h.write {
            listOf(before,current,after,batch,delivered,following).forEach(h.store.triggers::save)
            h.store.tickets.save(own);h.worker("own")
            h.store.triggers.saveDisposition(current.id,TriggerDisposition(mutableListOf("own","other"),"002",decisionId="private-decision"))
            h.store.receipts.settle(OutboundMessage(key("ack",current.id),ChannelRef("feishu","chat:root",emptyMap()),"ack","ack"),"dropped","now")
        }
        val page=h.read("event/origin",ticketId="own")
        assertEquals("dropped",page.getString("acknowledgement"));assertEquals(0,page.getJSONObject("around").length());assertFalse(page.has("replied_to"))
        assertFalse(page.has("preview"));assertFalse(page.has("read"));assertFalse(page.toString().contains("other"));assertFalse(page.toString().contains("private-decision"))
        assertFalse(h.read("trigger/origin",offset=1,ticketId="own").has("around"))
        for(id in listOf(batch.id,delivered.id,following.id))assertEquals(id,h.read("trigger/"+id,ticketId="own").getString("trigger_id"))
        assertTrue(h.failure("trigger/after",ticketId="own") is UserError)
        assertEquals(before.id,h.read("trigger/origin").getJSONObject("replied_to").getString("trigger_id"))
        h.proof("trigger-worker",page)
    }
    @Test fun settingsUseActualRevisionsAndHideLargePolicyListsInTheSummary():Unit = fixture().use { h->
        val view=h.read("settings");assertEquals(1,view.getJSONObject("policy").getJSONObject("allowed").getInt("feishu"))
        assertFalse(view.toString().contains("ou_private"))
        for(block in listOf("policy","eval","executor","pause","source:github")) {
            val actual=JSONObject(h.read("settings/"+block,limit=8000).getString("text"))
            val expected=h.write{h.settings.block(block)}
            assertTrue(expected.similar(actual));assertEquals(h.store.blockRevision(block),actual.getLong("revision"))
        }
        assertTrue(h.failure("settings/source:missing") is UserError)
        assertEquals(0,h.externalWrites.get());h.proof("settings",view)
    }
    @Test fun promptResourcesKeepCurrentVersionBoundToSessionAndRejectUnseenRevisions():Unit = fixture().use { h->
        val origin=h.trigger("origin")
        h.write {
            h.store.triggers.save(origin);h.store.tickets.save(h.ticket("own",origin));h.worker("own")
            h.prompts.save(defaultPrompts().copy(scope="one"),0,"panel")
            h.bind("worker-own",1,listOf(0,1))
            h.prompts.save(defaultPrompts().copy(scope="two"),1,"panel")
        }
        assertEquals("prompts/1",h.read("prompts/current",ticketId="own").getString("resource"))
        assertEquals(0L,JSONObject(h.allText("prompts/0",ticketId="own")).getLong("revision"))
        assertContains(h.failure("prompts/2",ticketId="own"),"Unknown or inaccessible")
        assertContains(h.failure("prompts/defaults",ticketId="own"),"Unknown or inaccessible")
        assertContains(h.failure("prompts/99999999999999999999999999",ticketId="own"),"Unknown or inaccessible")
        val listing=h.read("prompts",limit=1);assertEquals(1L,listing.getLong("next_offset"))
        assertEquals("prompts/2",listing.getString("read"));assertEquals(2L,listing.getLong("revision"))
        val defaults=JSONObject(h.allText("prompts/defaults",limit=137))
        assertEquals(0,defaults.getInt("revision"));assertEquals(builtInParts().keys,defaults.getJSONObject("parts").keys().asSequence().toSet())
        h.write{h.pages.set(h.masterId+":prompt-preview/p","specific preview")}
        assertEquals("specific preview",h.read("prompt-preview/p").getString("text"))
        assertContains(h.failure("prompt-preview/p",ticketId="own"),"belongs to the main Session")
        h.proof("prompt-bound",h.read("prompts/current",ticketId="own"))
    }
    @Test fun sourcePagesFetchOnceAndUsePerSessionSnapshotsAndExplicitMissingSourceErrors():Unit = fixture().use { h->
        val origin=h.trigger("origin")
        h.write {h.store.triggers.save(origin);h.store.tickets.save(h.ticket("own",origin));h.worker("own")}
        val source=CompletableFuture<Any?>();h.githubBody=source
        val started=h.start("github/pulls/1",limit=20);h.write{assertEquals(1,h.githubCalls.get())}
        assertFalse(started.toCompletableFuture().isDone);assertTrue(h.pages.entries().isEmpty())
        h.proof("source-success-pending",JSONObject().put("isDone",started.toCompletableFuture().isDone).put("sourceCalls",h.githubCalls.get()))
        source.complete(linkedMapOf("body" to "old ".repeat(2000)))
        val first=h.finish(started);assertNotNull(first.get("next_offset"));assertEquals(1,h.githubCalls.get())
        h.proof("source-fetched",JSONObject(first.toString()))
        h.githubBody=CompletableFuture.completedFuture(linkedMapOf("body" to "new body"))
        val calls=h.githubCalls.get();val cached=h.read("github/pulls/1",offset=20,limit=40)
        assertTrue(cached.getString("text").contains("old "));assertEquals(1,h.githubCalls.get())
        h.proof("source-cached",cached.put("calls_before",calls).put("calls_after",h.githubCalls.get()))
        assertContains(h.failure("github/pulls/1",offset=20,ticketId="own"),"offset 0 first")
        assertTrue(h.read("github/pulls/1",ticketId="own").getString("text").contains("new body"));assertEquals(2,h.githubCalls.get())
        assertEquals("feishu",JSONObject(h.read("feishu/origin/message").getString("text")).getString("source"))
        assertEquals("origin",h.lastFeishu!!.triggerId);assertEquals("chat",h.lastFeishu!!.chatId)
        assertTrue(h.failure("feishu/missing/message",ticketId="own") is UserError)
        h.sourceAvailable=false
        assertContains(h.failure("github/pulls/1",offset=20),"not installed")
        h.proof("source-snapshot",first)
    }
    @Test fun cancellationAndFailedSourceReadsNeverCacheAFalseSuccessfulPage():Unit = fixture().use { h->
        val pending=CompletableFuture<Any?>();h.githubBody=pending
        val signal=CancelSignal();val work=h.start("github/pulls/2",signal=signal)
        h.write{assertEquals(1,h.githubCalls.get())}
        h.proof("source-pending",JSONObject().put("isDone",work.toCompletableFuture().isDone).put("sourceCalls",h.githubCalls.get()))
        assertFalse(work.toCompletableFuture().isDone);signal.cancel();pending.complete(mapOf("secret" to "late"))
        val cancelled=failed(work);assertTrue(cancelled is CancellationException);assertNull(h.pages.get(h.masterId+":github/pulls/2"))
        h.githubBody=CompletableFuture<Any?>().also{it.completeExceptionally(IllegalStateException("source offline"))}
        assertContains(h.failure("github/pulls/3"),"source offline");assertNull(h.pages.get(h.masterId+":github/pulls/3"))
        h.proof("source-rejected",JSONObject().put("cancelled",signal.isCancelled).put("cached",h.pages.entries().size)
            .put("completedExceptionally",work.toCompletableFuture().isCompletedExceptionally).put("failureClass",cancelled.javaClass.name))
    }
    @Test fun aRevokedFollowCannotPopulateTheCacheAfterAnExternalReadCompletes():Unit = fixture().use { h->
        val own=h.ticket("own",h.trigger("origin")).copy(follows=mutableListOf(Follow("feishu:watched",false)))
        val watched=h.trigger("watched",thread="watched")
        h.write{h.store.tickets.save(own);h.store.triggers.save(watched);h.worker("own")}
        val pending=CompletableFuture<Any?>();h.feishuPending=pending
        val work=h.start("feishu/watched/message",ticketId="own")
        h.write {assertNotNull(h.lastFeishu);val changed=h.store.tickets.get("own")!!;changed.follows!!.clear();h.store.tickets.save(changed)}
        assertFalse(work.toCompletableFuture().isDone);pending.complete(mapOf("body" to "must not be disclosed"))
        val error=failed(work);assertTrue(error is UserError);assertEquals("notReached",(error as UserError).code)
        assertNull(h.pages.get("worker-own:feishu/watched/message"))
        h.proof("source-permission-revoked",JSONObject().put("error",error.code).put("follows",h.store.tickets.get("own")!!.follows!!.size)
            .put("cached",h.pages.entries().size).put("completedExceptionally",work.toCompletableFuture().isCompletedExceptionally))
    }
    @Test fun missingSessionAndForbiddenResourceProduceActualRefusalsWithoutWritingState():Unit = fixture().use { h->
        val source=h.trigger("origin")
        h.write{h.store.triggers.save(source);h.store.tickets.save(h.ticket("own",source));h.worker("own")}
        val before=h.write{h.store.tickets.get("own")!!.toJson().toString()}
        val forbidden=h.failure("tickets",ticketId="own");assertContains(forbidden,"belongs to the main Session")
        h.proof("resource-denied",JSONObject().put("error",forbidden.message).put("sessionExists",h.inbox.session("worker-own")!=null))
        val missing=h.failure("ticket/own",ticketId="missing");assertContains(missing,"Unknown Session")
        val after=h.write{h.store.tickets.get("own")!!.toJson().toString()};assertEquals(before,after)
        h.proof("session-denied",JSONObject().put("error",missing.message).put("sessionExists",h.inbox.session("worker-missing")!=null).put("unchanged",before==after))
    }
    @Test fun modelsRouteTheRealCatalogueResultAndPropagateProviderFailures():Unit = fixture().use { h->
        val result=h.read("models");assertEquals("p",result.getJSONObject("default").getString("provider"))
        assertEquals(2,result.getJSONArray("providers").getJSONObject(0).getInt("count"))
        assertEquals("two",h.read("models/p",offset=1,limit=1).getJSONArray("items").getJSONObject(0).getString("id"))
        assertContains(h.failure("models/missing"),"Unknown model provider")
        h.catalog=CompletableFuture<ResourceModelCatalog>().also{it.completeExceptionally(IllegalStateException("catalog offline"))}
        assertContains(h.failure("models"),"catalog offline");h.proof("models",result)
    }
    @Test fun transcriptReadsActualDurableHistoryWithStableIndicesAndNoReasoning():Unit = fixture().use { h->
        val origin=h.trigger("origin")
        h.write {
            h.store.triggers.save(origin);h.store.tickets.save(h.ticket("own",origin));h.worker("own")
            h.inbox.append("worker-own",SessionMessage("system",JSONObject().put("role","system").put("content","private instructions"),JSONObject()),SessionBox.history)
            h.inbox.append("worker-own",SessionMessage("user",JSONObject().put("role","user").put("content","actual question"),JSONObject()),SessionBox.history)
            h.inbox.append("worker-own",SessionMessage("answer",JSONObject().put("role","assistant").put("content",JSONArray()
                .put(JSONObject().put("type","reasoning").put("text","hidden chain"))
                .put(JSONObject().put("type","text").put("text","Visible answer."))),JSONObject()),SessionBox.history)
        }
        val rows=h.read("ticket/own/transcript",ticketId="own").getString("text").lines().map(::JSONObject)
        assertEquals(listOf("ticket/own/message/2","ticket/own/message/1"),rows.map{it.getString("read")})
        assertEquals("Visible answer.",rows[0].getString("preview"))
        val message=JSONObject(h.allText("ticket/own/message/2",limit=7,ticketId="own"))
        assertFalse(message.toString().contains("hidden chain"));assertEquals("assistant/message",message.getString("type"))
        assertContains(h.failure("ticket/own/message/0",ticketId="own"),"Unknown transcript entry")
        assertContains(h.failure("ticket/own/message/9999999999999999999999",ticketId="own"),"Unknown transcript entry")
        assertContains(h.failure("ticket/other/transcript",ticketId="own"),"does not belong")
        h.proof("transcript",JSONObject().put("rows",JSONArray(rows)).put("message",message))
    }
    @Test fun assistantOriginalManifestIsReadableOnlyWithTheTriggerAndNeverSpreadsArbitraryMetadata():Unit = fixture().use { h->
        val source=h.trigger("original",source="assistant",extra=mapOf("originMessageId" to "trusted-message","workspaceBinding" to "DO-NOT-EXPOSE",
            "attachments" to listOf(mapOf("id" to "file-id","name" to "paper.pdf","mediaType" to "application/pdf","sha256" to "a".repeat(64),"path" to "PRIVATE-PATH"))))
        h.write {h.store.triggers.save(source);h.store.tickets.save(h.ticket("own",source));h.worker("own");h.store.tickets.save(h.ticket("other",h.trigger("different")));h.worker("other")}
        val page=h.read("trigger/original",ticketId="own")
        val details=page.getJSONObject("source_details")
        assertEquals("trusted-message",details.getString("origin_message_id"));assertEquals(4,details.getJSONArray("attachments").getJSONObject(0).length())
        assertFalse(page.toString().contains("DO-NOT-EXPOSE"));assertFalse(page.toString().contains("PRIVATE-PATH"))
        assertTrue(h.failure("trigger/original",ticketId="other") is UserError);h.proof("assistant-originals",details)
    }
    @Test fun utf16PagesAndLruRetainTheExactStringAndDoNotOverflow():Unit = fixture().use { h->
        val value="A\uD83D\uDE80B\uD800end"
        val original=h.trigger("utf16",text=value)
        h.write{h.store.triggers.save(original)}
        assertEquals(value,h.allText("trigger/utf16",limit=1))
        val huge=h.read("trigger/utf16",offset=Long.MAX_VALUE)
        assertEquals("",huge.getString("text"));assertEquals(Long.MAX_VALUE,huge.getLong("offset"));assertTrue(huge.isNull("next_offset"))
        val cache=RuntimeTextCache(4);cache.set("a","aa");cache.set("b","\uD83D\uDE80");assertEquals("aa",cache.get("a"))
        cache.set("c","cc");assertNull(cache.get("b"));assertEquals(listOf("a","c"),cache.entries().map{it.first})
        cache.set("large","oversized");assertEquals(listOf("large"),cache.entries().map{it.first})
        assertContains(h.failure("ticket"),"Unknown context resource");assertContains(h.failure("triggers",offset=-1),"offset")
        assertContains(h.failure("triggers",limit=8001),"limit")
        h.proof("utf16",JSONObject().put("units",value.length).put("largeOffset",huge))
    }
    @Test fun exportsActualStoreResourceResultsForThePinnedReferenceRouter():Unit = fixture("oracle").use { h->
        val origin=h.trigger("origin",text="A\u00a0\uFEFF B <code> & [link](url)",at="002")
        val batch=h.trigger("batch",thread="other",at="001",text="Batch\u00a0\uFEFF text")
        val stranger=h.trigger("stranger",thread="other",at="003").copy(url="")
        val own=h.ticket("own",origin).copy(origin=Origin("origin",listOf("origin","batch")),
            inputs=mutableListOf(TicketInput("note","note","001",text="A note"),TicketInput("text","text","002",text="short"),
                TicketInput("source","trigger","003",triggerId="origin"),TicketInput("reopen","reopen","004",decisionId="decision-hidden")),
            follows=mutableListOf(Follow("github:9",true)),attention=Attention("ask","Question",""))
        own.assignments[0].report=Report("progress","done ".repeat(30),"004")
        val other=h.ticket("other",stranger)
        val threads=listOf(AgentThread("feishu:chat:root",ThreadRef("feishu","chat:root"),"001",subscriptions=mutableListOf("own","other"),context=mutableListOf("own")),
            AgentThread("github:9",ThreadRef("github","9"),"001",meta=mapOf("label" to "Followed")))
        val decisions=(0..5).map { h.decision("decision"+it,origin,"own") }
        h.write {
            listOf(origin,batch,stranger).forEach(h.store.triggers::save);listOf(own,other).forEach(h.store.tickets::save)
            threads.forEach(h.store.threads::save);decisions.forEach(h.store.decisions::save);h.worker("own")
            h.store.triggers.saveDisposition("origin",TriggerDisposition(mutableListOf("own","other"),"002",decisionId="decision0"))
            h.inbox.append("worker-own",SessionMessage("m0",JSONObject().put("role","assistant").put("content",JSONArray()
                .put(JSONObject().put("type","reasoning").put("text","hidden"))
                .put(JSONObject().put("type","text").put("text","visible transcript"))),JSONObject()),SessionBox.history)
            h.pages.set(h.masterId+":prompt-preview/me","preview body")
        }
        val cases=mutableListOf<JSONObject>()
        fun observe(resource:String,worker:Boolean=false,offset:Long=0,limit:Int=8000) {
            val row=JSONObject().put("resource",resource).put("offset",offset).put("limit",limit)
            if(worker)row.put("ticketId","own")
            try {
                val result=h.read(resource,offset,limit,if(worker)"own" else null);row.put("actual",result)
                if(result.has("text"))row.put("wholeText",h.allText(resource,ticketId=if(worker)"own" else null))
            } catch(error:ExecutionException) {row.put("error",unwrapResource(error.cause!!).message)}
            cases.add(row)
        }
        listOf("tickets","triggers","threads","thread/feishu:chat:root","decisions","decision/decision0","ticket/own",
            "ticket/own/assignment","ticket/own/assignments","ticket/own/inputs","ticket/own/result","ticket/own/report/a0",
            "ticket/own/transcript","ticket/own/message/0","ticket/own/input/text","ticket/own/input/source","ticket/own/input/note",
            "trigger/origin","settings","settings/policy","settings/eval","prompts","prompts/current","prompts/0","prompts/defaults",
            "prompt-preview/me","models","models/p","event/origin","task/own/assignment","observation/decision0").forEach {observe(it)}
        listOf("thread/feishu:chat:root","thread/github:9","ticket/own","ticket/own/inputs","trigger/origin","trigger/batch",
            "ticket/other","trigger/stranger","decisions","models","prompts/defaults").forEach{observe(it,true)}
        observe("tickets",offset=1,limit=1);observe("ticket/own/inputs",offset=2,limit=1)
        val version=h.write{h.prompts.current().toJson()}
        val promptHistory=h.write{h.prompts.history().revisions.map{it.toJson()}}
        val settingsBlocks=JSONObject();listOf("policy","eval","executor","pause","source:github").forEach {name->settingsBlocks.put(name,h.write{h.settings.block(name)})}
        val snapshot=JSONObject().put("masterId",h.masterId).put("settings",h.store.settings().toJson())
            .put("settingsView",h.read("settings")).put("settingsBlocks",settingsBlocks)
            .put("triggers",JSONArray(listOf(origin,batch,stranger).map{it.toJson()})).put("tickets",JSONArray(listOf(own,other).map{it.toJson()}))
            .put("threads",JSONArray(threads.map{it.toJson()})).put("decisions",JSONArray(decisions.map{it.toJson()}))
            .put("dispositions",JSONObject().put("origin",h.store.triggers.disposition("origin")!!.toJson()))
            .put("promptVersion",version).put("promptHistory",JSONArray(promptHistory))
            .put("promptStatus",JSONObject().put("revision",0).put("notificationPending",false).put("sessions",JSONArray()
                .put(JSONObject().put("sessionId",h.masterId).put("revision",0)).put(JSONObject().put("sessionId","worker-own").put("revision",0))))
            .put("events",JSONArray().put(JSONObject().put("type","assistant/message").put("data",JSONObject().put("message",
                h.inbox.messages("worker-own",SessionBox.history).single().message()))))
            .put("models",JSONObject().put("default",JSONObject().put("provider","p").put("model","one"))
                .put("groups",JSONArray().put(JSONObject().put("id","p").put("name","Provider").put("models",JSONArray().put(JSONObject().put("id","one")).put(JSONObject().put("id","two")))))
                .put("failures",JSONArray())).put("cases",JSONArray(cases))
        h.proof("reference-router",snapshot)
        assertEquals(44,cases.size)
    }
    private fun strings(array:JSONArray,key:String)=(0 until array.length()).map{array.getJSONObject(it).getString(key)}
    private fun assertContains(error:Throwable,text:String)=assertTrue(error.toString(),error.message.orEmpty().contains(text))
}

private fun failed(work:CompletionStage<*>):Throwable {
    try{work.toCompletableFuture().get(10,TimeUnit.SECONDS);error("Expected failure")}
    catch(error:ExecutionException){return unwrapResource(error.cause!!)}
    catch(error:CancellationException){return error}
}
private fun unwrapResource(error:Throwable):Throwable=if(error is CompletionException&&error.cause!=null)unwrapResource(error.cause!!)else error

private class ResourceFixture(private val root:File):WorkspaceRuntimeHost,RuntimeResourceHost,AutoCloseable {
    private val workspace=AssistantWorkspaceRef(root.name,"binding-"+root.name)
    private val initial=SuperAgentSettings(policy=PolicyConfig(sources=mapOf("feishu" to SourcePolicy(allowed=listOf(AllowedSender("ou_private"))))),
        sources=mapOf("github" to SourceInstance(true,emptyMap()),"feishu" to SourceInstance(true,emptyMap())))
    val runtime=WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,File(root,"state"),initial),this)
    override val store get()=runtime.store
    override val inbox get()=runtime.inbox
    override val masterId get()=runtime.masterId
    override val control get()=runtime.control
    override val pages=RuntimeTextCache(100_000)
    override val prompts=RuntimePrompts(store,{100_000},{emptyList()},{true})
    val externalWrites=AtomicInteger()
    override val settings=RuntimeSettings(runtime,object:RuntimeSettingsHost {
        override fun configured()=false
        override fun validateRoleModel(role:SessionRole,candidate:RoleModel,signal:CancelSignal):CompletionStage<Unit> {externalWrites.incrementAndGet();error("No model writes in read tests")}
        override fun checkAccounts(block:String,candidate:SuperAgentSettings,signal:CancelSignal):CompletionStage<Unit> {externalWrites.incrementAndGet();error("No account writes in read tests")}
        override fun blockCommands(blocked:List<String>,signal:CancelSignal):CompletionStage<Unit> {externalWrites.incrementAndGet();error("No command changes in read tests")}
        override fun restart(){externalWrites.incrementAndGet();error("No restart in read tests")}
        override fun compareLabels(first:String,second:String)=first.compareTo(second)
    })
    private val resource=RuntimeResources(this)
    private val sessions=linkedSetOf<String>()
    val githubCalls=AtomicInteger()
    private val authority=CopyOnWriteArrayList<JSONObject>()
    private val completedReads=AtomicInteger()
    var githubBody:CompletionStage<Any?> = CompletableFuture.completedFuture(mapOf("source" to "github"))
    var feishuPending:CompletableFuture<Any?>?=null
    var lastFeishu:ResourceFeishuRef?=null
    var sourceAvailable=true
    var catalog:CompletionStage<ResourceModelCatalog> = CompletableFuture.completedFuture(ResourceModelCatalog(
        mapOf("provider" to "p","model" to "one"),listOf(ResourceModelProvider("p","Provider",listOf(mapOf("id" to "one"),mapOf("id" to "two")))),emptyList()))
    init {
        runtime.ready.get(10,TimeUnit.SECONDS)
        write {inbox.ensure(SessionInfo(masterId,root.canonicalPath,"Main",SessionRole.orchestrator));sessions.add(masterId);bind(masterId,0,listOf(0))}
    }
    fun <T> write(work:()->T):T=runtime.command(work).get(10,TimeUnit.SECONDS)
    fun start(name:String,offset:Long=0,limit:Int?=null,ticketId:String?=null,signal:CancelSignal=CancelSignal()):CompletionStage<Any?> =
        write{resource.read(name,offset,limit,ticketId,signal)}
    fun read(name:String,offset:Long=0,limit:Int?=null,ticketId:String?=null):JSONObject =
        finish(start(name,offset,limit,ticketId))
    fun finish(work:CompletionStage<Any?>):JSONObject =
        (work.toCompletableFuture().get(10,TimeUnit.SECONDS) as JSONObject).also{completedReads.incrementAndGet()}
    fun failure(name:String,offset:Long=0,limit:Int?=null,ticketId:String?=null)=failed(start(name,offset,limit,ticketId))
    fun allText(name:String,limit:Int=4000,ticketId:String?=null):String {
        val text=StringBuilder();var offset=0L
        while(true) {val page=read(name,offset,limit,ticketId);text.append(page.getString("text"));if(page.isNull("next_offset"))return text.toString();offset=page.getLong("next_offset")}
    }
    fun worker(id:String) {val session=workerSessionId(id);inbox.ensure(SessionInfo(session,root.canonicalPath,id,SessionRole.worker));sessions.add(session);bind(session,0,listOf(0))}
    fun bind(session:String,revision:Long,seen:List<Long>) {
        inbox.saveState(session,"resource-test-revision",revision.toString());inbox.saveState(session,"resource-test-seen",JSONArray(seen).toString())
    }
    override fun checkRead(sessionId:String,ticketId:String?,signal:CancelSignal) {
        check(java.lang.Thread.currentThread().name.startsWith("superagent-workspace-")) { "Resource read escaped workspace control" }
        val observed=JSONObject().put("session",sessionId).put("ticket",ticketId?:JSONObject.NULL)
        try {
            signal.ensureActive();checkWorkspace(workspace)
            val actual=inbox.session(sessionId)?:error("Unknown Session")
            require(if(ticketId==null)actual.role==SessionRole.orchestrator&&sessionId==masterId else actual.role==SessionRole.worker&&sessionId==workerSessionId(ticketId))
            observed.put("allowed",true)
        }catch(error:Throwable){observed.put("allowed",false).put("error",error.message);throw error}
        finally{authority.add(observed)}
    }
    override fun promptVersion(sessionId:String)=prompts.version(inbox.state(sessionId,"resource-test-revision")!!.toLong())
    override fun mayRead(sessionId:String,revision:Long)=JSONArray(inbox.state(sessionId,"resource-test-seen")).let{a->(0 until a.length()).any{a.getLong(it)==revision}}
    override fun promptStatus()=ResourcePromptStatus(prompts.current().revision,false,sessions.map{ResourceSessionRevision(it,inbox.state(it,"resource-test-revision")!!.toLong())})
    override fun modelRetry(sessionId:String?)=emptyMap<String,Any?>()
    override fun modelCatalog(signal:CancelSignal)=catalog
    override fun sourceInstalled(source:String)=sourceAvailable&&runtime.sources.kind(source)!=null
    override fun feishuPageSize()=20
    override fun readGithub(resource:String,signal:CancelSignal):CompletionStage<Any?> {githubCalls.incrementAndGet();return githubBody}
    override fun readFeishu(ref:ResourceFeishuRef,resource:String,pageSize:Int,signal:CancelSignal):CompletionStage<Any?> {
        lastFeishu=ref;return feishuPending?:CompletableFuture.completedFuture(mapOf("source" to "feishu","resource" to resource,"pageSize" to pageSize))
    }
    override fun sourceLink(trigger:Trigger,signal:CancelSignal)=CompletableFuture.completedFuture(trigger.url?.let{mapOf("source_url" to it)}?:emptyMap())
    override fun sourceLink(trigger:Trigger)=sourceLink(trigger,CancelSignal())
    fun trigger(id:String,thread:String="chat:root",at:String="001",text:String="source text",source:String="feishu",
                message:String=id,extra:NativeData=emptyMap()):Trigger=Trigger(id,source,listOf(ThreadRef(source,thread)),ActorRef(source,"person"),true,at,text,
        mapOf("chatId" to "chat","messageId" to message)+extra,url="https://example.invalid/"+id)
    fun ticket(id:String,trigger:Trigger)=Ticket(id,"Ticket "+id,"decision-"+id,Mandate("explicit","internal-policy",emptyMap(),trigger.actor,"scope"),
        mutableListOf(),mutableListOf(Assignment("a0","running","001")),mutableListOf(),mutableListOf(),"001","001",Origin(trigger.id,listOf(trigger.id)),
        execution=Execution(id,File(root,id).path,"execution assignment"))
    fun decision(id:String,trigger:Trigger,ticketId:String)=Decision(id,"eval",threadKey(trigger.threads.first()),listOf(trigger.id),"internal-policy","001","accept",
        listOf(Reason("said",mapOf("text" to "accepted"))),"explicit",ticketId,ticket(ticketId,trigger).mandate,mapOf("source" to "fixture audit"))
    fun proof(name:String,value:JSONObject) {
        System.getProperty("resourcesEvidence")?.let { path->
            val result=JSONObject(value.toString()).put("_authority",JSONArray(authority)).put("_completedReads",completedReads.get())
                .put("_sourceCalls",githubCalls.get()).put("_cacheEntries",JSONArray(pages.entries().map{JSONObject().put("key",it.first).put("chars",it.second.length)}))
            File(path).apply{mkdirs()}.resolve(name+".json").writeText(jsonText(result))
        }
    }
    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)
    override fun configured()=false
    override fun checkWorkspace(workspace:AssistantWorkspaceRef){require(workspace==this.workspace)}
    override fun environment(ticket:Ticket)=emptyMap<String,String>()
    override fun sourceKinds(runtime:WorkspaceRuntime)=listOf("github","feishu","assistant").map { SourceKind(it,Localized(it,it),Localized("",""),{value->value}) }
    override fun modelHost(runtime:WorkspaceRuntime)=object:NativeSessionsHost {
        override fun openModel(info:SessionInfo):ModelSession=error("Read fixture cannot start models")
        override fun tools(info:SessionInfo,cancellation:CancelSignal):HarnessTools=error("Read fixture cannot execute tools")
        override fun systemPrompt(info:SessionInfo):String=error("Read fixture cannot start model prompts")
        override fun checkActive(info:SessionInfo)=Unit
    }
    override fun directories(runtime:WorkspaceRuntime)=object:WorkspaceDirectories {
        override fun exists(directory:String):CompletionStage<Boolean> = error("Read fixture cannot prepare directories")
        override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit> = error("Read fixture cannot prepare directories")
    }
    override fun background(runtime:WorkspaceRuntime)=NativeWorkerBackground(runtime.sessions,null,null,runtime.control)
    override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> = error("Read fixture has no repository I/O")
    override fun checkedImText(text:String)=text
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject)=Unit
    override fun close(){settings.close();runtime.close()}
}
