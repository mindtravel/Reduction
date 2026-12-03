package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.reportRelay
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.submitAssistant
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.ReplyRequest
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceCommands
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketOfSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationPromptPreview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationScope
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.ChannelLink
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceChannel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** D10: a ready relay creates a bounded result-reply obligation on the main session. */
class SuperAgentReplyObligationTest {
    @get:Rule val folder=TemporaryFolder()

    @Test fun aRelayIgnoredOnceIsRemindedAndTheResultReachesTheConversation() {
        ObligationFixture(File(folder.root,"retry-ok"),"retry-ok").use { h ->
            h.ignoreReports.set(1)
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference,h).get(5,TimeUnit.SECONDS)
            val ticket=h.awaitTicket(runtime){it.ended?.outcome=="completed"}
            val delivered=h.awaitDelivery{it.optString("kind")=="reply"&&it.optString("text")=="Result for retry-ok"}
            assertEquals(ticket.id,delivered.optString("ticketId"))
            assertTrue("D10a must record the ready relay",h.event("delivery.owed","D10a"))
            assertTrue("D10c must remind once after the ignored turn",
                h.observed.any{it.optString("type")=="delivery.retry"&&it.optInt("attempt")==1&&it.optString("edge")=="D10c"})
            assertTrue("D10b must clear the obligation when orchestrator_reply runs",h.event("delivery.replied","D10b"))
            assertFalse("A recovered delivery must not send the visible failure",h.observed.any{it.optString("type")=="delivery.failed"})
            assertEquals("A recovered delivery needs one reminder",1,h.reminders.size)
            assertEquals("The runtime sends exactly one reminder",1,h.observed.count{it.optString("type")=="delivery.retry"})
            val reminder=h.reminders.single()
            assertEquals(ticket.id,reminder.getString("ticket_id"))
            assertTrue("The reminder names the required tool",reminder.getString("text").contains("orchestrator_reply"))
            assertTrue("The reminder carries the ticket id",reminder.getString("text").contains(ticket.id))
            h.record("reply-obligation-recovered",listOf(
                h.edge("D10a","Owed"),h.edge("D10c","Retrying",1),h.edge("D10d","Settled")))
        }
    }

    @Test fun aRelayIgnoredForeverEndsWithAVisibleFailureNoticeAndAClearTicketState() {
        ObligationFixture(File(folder.root,"retry-fail"),"retry-fail").use { h ->
            h.ignoreReports.set(Int.MAX_VALUE);h.ignoreReminder=true
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference,h).get(5,TimeUnit.SECONDS)
            val notice=h.awaitDelivery{it.optString("kind")=="delivery-failed"}
            val ticket=h.awaitTicket(runtime){it.ended?.outcome=="completed"}
            assertTrue(notice.getString("text").startsWith("交付失败"))
            assertTrue("The visible notice names the ticket",notice.getString("text").contains(ticket.id))
            assertEquals("Exactly two bounded reminders are sent",
                listOf(1,2),h.observed.filter{it.optString("type")=="delivery.retry"}.map{it.optInt("attempt")})
            assertTrue("D10f must report exhaustion",h.event("delivery.failed","D10f"))
            assertEquals("The ticket keeps its committed terminal state",ticket.ended?.outcome,"completed")
            assertFalse("No fabricated result reply is delivered",
                h.savedDeliveries().any{it.optString("kind")=="reply"})
            Thread.sleep(250)
            assertEquals("No retry is queued after exhaustion",
                2,h.observed.count{it.optString("type")=="delivery.retry"})
            h.record("reply-obligation-exhausted",listOf(
                h.edge("D10a","Owed"),h.edge("D10c","Retrying",1),h.edge("D10e","Retrying",2),h.edge("D10f","Notified")))
        }
    }
}

/** Only the external model and authenticated Source are fixtures; Engine, queues and session are real. */
private class ObligationFixture(private val root:File,private val workspaceId:String) :
    WorkspaceRuntimeHost,AssistantIngressHost,AutoCloseable {
    val reference=AssistantMessageRef("library","conversation","request")
    private val workspace=AssistantWorkspaceRef(workspaceId,"binding-"+workspaceId)
    val stateDirectory=File(root,"runtime")
    private val initialSettings=SuperAgentSettings(policy=PolicyConfig(sources=mapOf("assistant" to
        SourcePolicy(allowed=listOf(AllowedSender("person"))))))
    val ignoreReports=AtomicInteger()
    var ignoreReminder=false
    val observed=CopyOnWriteArrayList<JSONObject>()
    val reminders=CopyOnWriteArrayList<JSONObject>()
    val modelRequests=AtomicInteger()
    private val io=Executors.newCachedThreadPool()
    private val source=JdbcSqliteDatabase(File(root,"conversation.sqlite"))
    private var active:WorkspaceRuntime?=null
    init { source.transaction{
        it.execute("CREATE TABLE original(id TEXT PRIMARY KEY, body TEXT NOT NULL, at INTEGER NOT NULL)")
        it.execute("INSERT INTO original VALUES(?,?,?)",reference.messageId,"Deliver the result for "+workspaceId,1796083200000L)
        it.execute("CREATE TABLE delivery(id TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }}
    fun open():WorkspaceRuntime=WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,stateDirectory,initialSettings),this).also{active=it}
    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)
    override fun configured()=true
    override fun checkWorkspace(workspace:AssistantWorkspaceRef){require(workspace==this.workspace)}
    override fun environment(ticket:Ticket)=emptyMap<String,String>()
    override fun sourceLink(trigger:Trigger)=CompletableFuture.completedFuture(emptyMap<String,String>())
    override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> =
        CompletableFuture<String>().also{it.completeExceptionally(IllegalArgumentException("No repository resource in this fixture"))}
    override fun checkedImText(text:String)=text
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject){observed.add(JSONObject(data.toString()).put("type",type))}
    override fun background(runtime:WorkspaceRuntime):WorkerBackground =
        NativeWorkerBackground(runtime.sessions,null,null,runtime.control)
    override fun directories(runtime:WorkspaceRuntime)=NativeWorkspaceDirectories(object:WorkspaceCommands {
        override fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture<Unit>().also{it.completeExceptionally(IllegalArgumentException("Fixture has no prepare command"))}
        override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit> {
            signal.ensureActive();check(File(directory).isDirectory&&File(directory).canWrite())
            return CompletableFuture.completedFuture(Unit)
        }
    },io,runtime.control)
    override fun sourceKinds(runtime:WorkspaceRuntime)=listOf(SourceKind("assistant",Localized("对话","Chat"),Localized("",""),{it},
        scope={meta,_->ScopeResult(meta["workspaceId"]==workspaceId)},channel=object:SourceChannel {
            override fun send(message:OutboundMessage):CompletionStage<SendResult> {
                source.transaction{it.execute("INSERT OR IGNORE INTO delivery VALUES(?,?)",message.id,message.toJson().toString())}
                return CompletableFuture.completedFuture(SendResult.sent)
            }
            override fun link(address:Map<String,String>,links:Map<String,String>)=ChannelLink("",Localized("对话","Chat"))
        }))
    override fun <T> withAuthorizedMessage(workspace:AssistantWorkspaceRef,reference:AssistantMessageRef,accept:(PersistedAssistantMessage)->T):T =
        synchronized(this) {
            checkWorkspace(workspace);require(reference==this.reference)
            val row=source.withSession{it.query("SELECT body,at FROM original WHERE id=?",reference.messageId).single()}
            accept(PersistedAssistantMessage(reference,AssistantMessageRole.USER,"person",row.long(1),row.text(0)))
        }
    override fun modelHost(runtime:WorkspaceRuntime):NativeSessionsHost = object:NativeSessionsHost {
        override fun checkActive(info:SessionInfo){check(info.directory.startsWith(stateDirectory.canonicalPath))}
        override fun systemPrompt(info:SessionInfo)="Execute the supplied isolated runtime test request using declared tools."
        override fun openModel(info:SessionInfo):ModelSession = object:ModelSession {
            override val binding=ModelBinding("fixture","runtime-test",workspaceId)
            override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
            override fun importContinuation(value:ModelContinuation){}
            override fun exportContinuation():ModelContinuation?=null
            override fun close(){}
            override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit) {
                input.cancellation.ensureActive();modelRequests.incrementAndGet()
                val results=input.messages.filter{it.role==Role.TOOL}.mapNotNull{it.toolCallId}.toSet()
                fun call(id:String,name:String,args:JSONObject) {
                    emit(ChatStreamEvent.ToolCallDelta(0,id,name,args.toString()));emit(ChatStreamEvent.Finished("tool_calls"));emit(ChatStreamEvent.Done)
                }
                fun finish() {emit(ChatStreamEvent.Content("Finished"));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)}
                if(info.role==SessionRole.worker) {
                    val generation=active?.store?.tickets?.list()?.singleOrNull()?.assignments?.size ?: 1
                    if("file-call-$generation" !in results){call("file-call-$generation","write_result",
                        JSONObject().put("text","artifact for "+workspaceId));return}
                    if("report-call-$generation" !in results){call("report-call-$generation","report_result",JSONObject());return}
                } else for(message in input.messages.asReversed().filter{it.role==Role.USER}) {
                    val value=runCatching{JSONObject(message.content.orEmpty())}.getOrNull()?:continue
                    when(value.optString("kind")) {
                        "candidate" -> {
                            val id=value.getString("trigger_id")
                            if("route-$id" !in results){call("route-$id","accept_request",JSONObject().put("trigger_id",id));return}
                        }
                        "worker_report" -> {
                            val id=value.getJSONObject("ticket").getString("ticket_id")
                            if(ignoreReports.getAndUpdate{ if(it>0)it-1 else 0 }>0){finish();return}
                            if("reply-$id" !in results){call("reply-$id","reply_result",JSONObject().put("ticket_id",id));return}
                        }
                        "delivery_reminder" -> {
                            val id=value.getString("ticket_id")
                            // A reminder spans the tool-call round and its follow-up round; count it once.
                            if("reply-$id" !in results)reminders.add(value)
                            if(ignoreReminder){finish();return}
                            if("reply-$id" !in results){call("reply-$id","reply_result",JSONObject().put("ticket_id",id));return}
                        }
                    }
                }
                finish()
            }
        }
        override fun tools(info:SessionInfo,cancellation:CancelSignal)=object:HarnessTools {
            override fun declarations()=if(info.role==SessionRole.worker)listOf(
                ToolSpec("write_result","Write isolated result",listOf(ToolParam("text","Text"))),ToolSpec("report_result","Report result",emptyList()))
            else listOf(ToolSpec("accept_request","Accept request",listOf(ToolParam("trigger_id","ID"))),
                ToolSpec("reply_result","Reply result",listOf(ToolParam("ticket_id","ID"))))
            override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult {
                cancellation.ensureActive()
                val args=JSONObject(call.arguments)
                val output=when(call.name) {
                    "accept_request"->runtime.mainCommand{it.decide(args.getString("trigger_id"),Outcome.Accept(
                        "Write result","Write one isolated result",AssessmentReason.Words("The user requested this"),name="write-result"))}
                        .get(5,TimeUnit.SECONDS).toJson().toString()
                    "write_result"->{
                        File(info.directory,"result.txt").writeText(args.getString("text"));"written"
                    }
                    "report_result"->runtime.command {
                        runtime.store.atomic {
                            val ticketId=requireNotNull(ticketOfSession(info.id))
                            val report=WorkerReport("ready","Result for "+workspaceId)
                            val ticket=runtime.engine.report(ticketId,report)
                            reportRelay(ticket,report)?.let(runtime::relay)
                            ticket.toJson().toString()
                        }
                    }.get(5,TimeUnit.SECONDS)
                    "reply_result"->{
                        val services=object:OrchestrationServices {
                            override val githubLogin=""
                            override fun checkSession(scope:OrchestrationScope){}
                            override fun wordCount(text:String)=text.split(Regex("\\s+")).count(String::isNotBlank)
                            override fun readResource(scope:OrchestrationScope,resource:String,offset:Long,limit:Int?,signal:CancelSignal):CompletionStage<Any?> =
                                CompletableFuture.failedFuture(IllegalStateException("unused"))
                            override fun pauseSettings(scope:OrchestrationScope,paused:Boolean):CompletionStage<JSONObject> =
                                CompletableFuture.failedFuture(IllegalStateException("unused"))
                            override fun saveSettings(scope:OrchestrationScope,block:String,value:Any?,revision:Long,signal:CancelSignal):CompletionStage<JSONObject> =
                                CompletableFuture.failedFuture(IllegalStateException("unused"))
                            override fun syncPolicy(scope:OrchestrationScope,source:String,signal:CancelSignal):CompletionStage<List<com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender>> =
                                CompletableFuture.failedFuture(IllegalStateException("unused"))
                            override fun previewPrompts(scope:OrchestrationScope,config:NativeData):OrchestrationPromptPreview =
                                error("unused")
                            override fun cachePromptPreview(scope:OrchestrationScope,resource:String,text:String)=error("unused")
                            override fun savePrompts(scope:OrchestrationScope,config:NativeData,baseRevision:Long,signal:CancelSignal):CompletionStage<JSONObject> =
                                CompletableFuture.failedFuture(IllegalStateException("unused"))
                            override fun readPull(scope:OrchestrationScope,number:Long,signal:CancelSignal):CompletionStage<Any> =
                                CompletableFuture.failedFuture(IllegalStateException("unused"))
                            override fun claimPull(scope:OrchestrationScope,ticketId:String,pull:Any):String? = error("unused")
                            override fun warn(message:String){}
                        }
                        val replyArgs=JSONObject().put("purpose","result").put("text","Result for "+workspaceId)
                            .put("ticket_id",args.getString("ticket_id"))
                        val result=OrchestrationTools(runtime,info,null,cancellation,services)
                            .execute(ToolCall("reply-tool","orchestrator_reply",replyArgs.toString()),
                                "reply-exec-"+args.getString("ticket_id"),"reply-request-"+args.getString("ticket_id"))
                        require(result.succeeded){result.text}
                        result.text
                    }
                    else->error("Unexpected tool")
                }
                return HarnessToolResult(output,true)
            }
        }
    }
    fun savedDeliveries():List<JSONObject> = source.withSession{it.query("SELECT value FROM delivery ORDER BY rowid").map{row->JSONObject(row.text(0))}}
    fun awaitDelivery(predicate:(JSONObject)->Boolean):JSONObject {
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
        while(System.nanoTime()<end) {
            savedDeliveries().firstOrNull(predicate)?.let{return it}
            Thread.sleep(20)
        }
        throw AssertionError("No saved conversation message matched; saw "+savedDeliveries())
    }
    fun awaitTicket(runtime:WorkspaceRuntime,predicate:(Ticket)->Boolean):Ticket {
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
        while(System.nanoTime()<end) {
            val ticket=runtime.command{runtime.store.tickets.list().singleOrNull()}.get(5,TimeUnit.SECONDS)
            if(ticket!=null&&predicate(ticket))return ticket
            Thread.sleep(20)
        }
        throw AssertionError("The ticket did not reach the expected state")
    }
    fun event(type:String,edge:String)=observed.any{it.optString("type")==type&&it.optString("edge")==edge}
    fun edge(event:String,state:String,retry:Int?=null)=JSONObject().put("event",event).put("state",state)
        .put("proof",JSONObject().put("retry",retry?:JSONObject.NULL))
    fun record(name:String,trace:List<JSONObject>) {
        (System.getProperty("workspaceRuntimeEvidence")?:System.getenv("SUPERAGENT_RUNTIME_EVIDENCE"))?.let { path->
            File(path).mkdirs();File(path,name+".json").writeText(JSONObject()
                .put("trace",JSONArray(trace)).put("observed",JSONArray(observed.toList())).toString(2))
        }
    }
    override fun close() {
        try {active?.close()} finally {source.close();io.shutdownNow();check(io.awaitTermination(5,TimeUnit.SECONDS))}
    }
}
