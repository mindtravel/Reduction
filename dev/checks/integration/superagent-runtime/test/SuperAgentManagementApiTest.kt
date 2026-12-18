package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceFeishuRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.defaultPrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ApiRequest
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ApiResponse
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.HttpHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.HttpMachine
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.MANAGEMENT_ROUTES
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.ManagementApi
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SetupState
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SourcePolicyPresentation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SourcePresentation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.page
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForPeople
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.default
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourcePolicySync
import java.io.File
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real Runtime, Engine, SQLite, Settings and Prompts. External Source/model APIs are explicit fixture ports. */
class SuperAgentManagementApiTest {
    @get:Rule val folder=TemporaryFolder()

    @Test fun all25RoutesUseActualStoresAndServices():Unit = fixture("all-routes").use { h ->
        val ticket=h.ticket()
        val before=h.command { h.runtime.store.tickets.get(ticket)!!.assignments.size }
        h.command { h.runtime.engine.report(ticket,WorkerReport("failed","Fixture worker reported failure")) }
        for(path in listOf("state","overview","search","sources","settings","threads","decisions","tickets","policy/history","models","prompts"))
            assertEquals(path,200,h.call("GET",path).status)
        assertEquals(200,h.call("GET","threads/assistant%3Aroom%2Fone").status)
        assertEquals(200,h.call("GET","tickets/"+ticket).status)
        assertEquals(200,h.call("POST","tickets/"+ticket+"/retry").status)
        assertEquals(before+1,h.command{h.runtime.store.tickets.get(ticket)!!.assignments.size})
        assertEquals(200,h.call("POST","tickets/"+ticket+"/stop").status)
        assertEquals("human",h.command{h.runtime.store.tickets.get(ticket)!!.ended!!.by})
        assertEquals(200,h.call("POST","threads/assistant%3Aroom%2Fone/unsubscribe").status)
        assertTrue(h.command{h.runtime.store.threads.get("assistant:room/one")!!.subscriptions.isEmpty()})
        h.command{h.runtime.engine.receive(Trigger("filtered","assistant",listOf(ThreadRef("assistant","unlisted")),
            ActorRef("assistant","outsider"),true,instantTime(Instant.now()),"Filtered message",emptyMap()))}
        assertEquals(200,h.call("POST","triggers/filtered/requeue").status)
        val decision=h.command{
            h.runtime.engine.receive(Trigger("unavailable","assistant",listOf(ThreadRef("assistant","unavailable")),ActorRef("assistant","person"),true,
                instantTime(Instant.now()),"Request with unavailable assessment",emptyMap(),addressed="direct"))
            h.runtime.engine.evaluateDue()
            h.runtime.engine.decide("unavailable",Outcome.Unavailable(AssessmentReason.Words("Fixture unavailable assessment"))).id
        }
        assertEquals(200,h.call("POST","decisions/"+decision+"/dismiss").status)
        assertTrue(h.command{h.runtime.store.decisions.get(decision)!!.dismissed==true})
        assertEquals(200,h.call("POST","sources/roster/labels").status)
        assertEquals("Team",h.command{(h.runtime.store.get("source-labels:roster") as JSONObject).getString("room")})
        h.settingsServicesConfigured=true
        assertEquals(200,h.call("POST","policy-sync/roster").status)
        assertEquals(listOf("new"),h.command{h.runtime.store.settings().policy.sources.getValue("roster").allowed.map{it.id}})
        assertEquals(1,h.labelsReads.get());assertEquals(1,h.syncReads.get())
        assertEquals(200,h.call("POST","executor/pause",mapOf("paused" to true)).status)
        assertTrue(h.command{h.runtime.store.settings().paused})
        val revision=h.command{h.runtime.store.blockRevision("eval")}
        val value=h.command{h.runtime.store.settings().eval.copy(timeoutSeconds=180).toValue()}
        assertEquals(200,h.call("PUT","settings/eval",mapOf("value" to value,"revision" to revision)).status)
        assertEquals(180,h.command{h.runtime.store.settings().eval.timeoutSeconds})
        val config=defaultPrompts().toValue()
        assertEquals(200,h.call("POST","prompts/preview",config).status)
        assertEquals(0L,h.command{h.services.prompts.current().revision})
        assertEquals(200,h.call("PUT","prompts",mapOf("config" to config,"baseRevision" to 0)).status)
        assertEquals(1L,h.command{h.services.prompts.current().revision})
        assertTrue(h.command{h.runtime.effects.pending(EffectKind.notice,"prompts")})
        assertEquals(200,h.call("POST","setup/check").status)
        assertTrue(h.restarts.get()>0)
        assertEquals(MANAGEMENT_ROUTES.toSet(),h.observations.map{it.getString("route")}.toSet())
        h.proof.put("ticket",ticket).put("assignmentCountBeforeRetry",before)
            .put("assignmentCountAfterRetry",h.command{h.runtime.store.tickets.get(ticket)!!.assignments.size})
            .put("endedBy",h.command{h.runtime.store.tickets.get(ticket)!!.ended!!.by})
            .put("paused",h.command{h.runtime.store.settings().paused}).put("timeoutSeconds",180)
            .put("promptRevision",1).put("promptNoticePending",true).put("sourceLabelsReads",h.labelsReads.get())
            .put("sourceSyncReads",h.syncReads.get()).put("automaticModelRequests",h.modelRequests.get())
        assertEquals(0,h.modelRequests.get())
    }

    @Test fun originalHttpFailuresKeepTheirStatusCodeValuesAndDoNotPersist():Unit = fixture("failures").use { h ->
        val before=h.command{h.runtime.store.settings().encode()}
        assertWire(h.call("GET","nothing/here"),404,mapOf("error" to "Unknown operation"))
        assertWire(h.call("POST","tickets/t9/retry"),404,mapOf("error" to "Ticket not found"))
        assertWire(h.call("GET","threads/absent"),404,mapOf("error" to "Thread not found"))
        assertWire(h.call("PUT","settings/source:absent",mapOf("value" to emptyMap<String,Any>(),"revision" to 0)),
            404,mapOf("error" to "Source not found"))
        assertWire(h.callRaw("POST","executor/pause","not json"),400,mapOf("error" to "The request body is not JSON"))
        assertWire(h.call("PUT","settings/executor",mapOf("value" to mapOf("prepare" to "x".repeat(128*1024)),"revision" to 0)),
            400,mapOf("error" to "Request exceeds 131072 bytes"))
        assertEquals(400,h.call("PUT","settings/pause",mapOf("value" to emptyMap<String,Any>(),"revision" to 0)).status)
        assertEquals(409,h.call("PUT","settings/eval",mapOf("value" to h.services.settings.current().eval.toValue(),"revision" to 7)).status)
        assertEquals(409,h.call("PUT","prompts",mapOf("config" to defaultPrompts().toValue(),"baseRevision" to 7)).status)
        val invalid=h.call("POST","executor/pause",mapOf("paused" to "yes"))
        assertEquals(400,invalid.status);assertEquals("paused",JSONObject(invalid.jsonText()).getJSONArray("issues").getJSONObject(0).getString("path"))
        for(path in listOf("sources/assistant/labels","policy-sync/assistant","policy-sync/ghost")) {
            val result=h.call("POST",path);assertEquals(400,result.status)
            val error=JSONObject(result.jsonText());assertTrue(error.has("code"));assertTrue(error.has("values"))
        }
        val missing=h.call("POST","triggers/missing/requeue")
        assertEquals(404,missing.status);assertEquals("unknownTrigger",JSONObject(missing.jsonText()).getString("code"))
        h.modelFailure=IllegalStateException("model catalog unavailable")
        assertWire(h.call("GET","models"),500,mapOf("error" to "model catalog unavailable"))
        assertEquals(before,h.command{h.runtime.store.settings().encode()})
        assertEquals(0L,h.command{h.services.prompts.current().revision})
        h.proof.put("settingsUnchanged",true).put("promptRevision",0)
    }

    @Test fun pathsPaginationAndPromptVersionReadsUseTheOriginalContract():Unit = fixture("query").use { h ->
        val ticket=h.ticket()
        val encoded=h.call("GET","threads/assistant%3Aroom%2Fone",query=mapOf("limit" to "500"))
        assertEquals(200,encoded.status);assertEquals("assistant:room/one",JSONObject(encoded.jsonText()).getString("key"))
        assertEquals(400,h.call("GET","threads/%ZZ").status)
        assertEquals(400,h.call("GET","threads/%E4%00").status)
        assertEquals(404,h.call("GET","tickets/").status)
        val page=h.call("GET","tickets",query=mapOf("offset" to "x","limit" to "500","state" to "wrong"))
        assertEquals(200,page.status);assertEquals(ticket,JSONObject(page.jsonText()).getJSONArray("items").getJSONObject(0).getString("id"))
        val decisions=h.call("GET","decisions",query=mapOf("kind" to "accept,reopen","offset" to "x","limit" to "500","window" to "24h"))
        assertEquals(200,decisions.status);assertTrue(JSONObject(decisions.jsonText()).isNull("next_offset"))
        assertEquals(400,h.call("GET","prompts",query=mapOf("revision" to "-1")).status)
        assertEquals(400,h.call("GET","prompts",query=mapOf("offset" to "wrong")).status)
        val saved=h.call("PUT","prompts",mapOf("config" to defaultPrompts().toValue(),"baseRevision" to 0))
        assertEquals(200,saved.status)
        val older=JSONObject(h.call("GET","prompts",query=mapOf("revision" to "0")).jsonText())
        assertEquals(0L,older.getJSONObject("current").getLong("revision"));assertEquals(1L,older.getLong("revision"))
        val state=JSONObject(h.call("GET","state").jsonText())
        assertTrue(state.getJSONObject("setup").isNull("accounts"))
        assertEquals(h.runtime.masterId,state.getString("masterId"))
        h.proof.put("ticket",ticket).put("encodedThread","assistant:room/one").put("savedPromptRevision",1)
    }

    @Test fun asyncCatalogRechecksAuthorityAndDoesNotHoldControlWhileWaiting():Unit = fixture("catalog-authority").use { h ->
        val gate=CompletableFuture<Any>();h.modelGate=gate
        val pending=h.api.handle(ApiRequest("GET","models"),h.invocation()).toCompletableFuture()
        h.command{Unit} // Queue drains while the external catalog remains pending.
        assertFalse(pending.isDone)
        h.authorized=false;gate.complete(mapOf("mustNotLeak" to true))
        val result=pending.get(5,TimeUnit.SECONDS)
        assertEquals(500,result.status);assertFalse(result.jsonText().contains("mustNotLeak"))
        h.proof.put("controlDrainedBeforeCompletion",true).put("oldCatalogReturned",false)
    }

    @Test fun fullComparisonRejectsDeletedMembersReorderedPagesAndFabricatedSuccess() {
        val expected=mapOf("status" to 409,"body" to mapOf("items" to listOf("a","b"),"next_offset" to null))
        assertNotNull(managementDifference(expected,expected+("status" to 200)))
        assertNotNull(managementDifference(expected,mapOf("status" to 409,"body" to mapOf("items" to listOf("a","b")))))
        assertNotNull(managementDifference(expected,mapOf("status" to 409,"body" to mapOf("items" to listOf("b","a"),"next_offset" to null))))
    }

    private fun fixture(name:String)=ManagementApiFixture(folder.newFolder(),name)
    private fun assertWire(result:ApiResponse,status:Int,body:Any) {
        assertEquals(status,result.status);assertNull(managementDifference(body,PolicyJson.parse(result.jsonText())))
    }
}

private class ManagementApiFixture(private val directory:File,private val name:String):WorkspaceRuntimeHost,AutoCloseable {
    private val workspace=AssistantWorkspaceRef("management-fixture","fixture-binding")
    val labelsReads=AtomicInteger();val syncReads=AtomicInteger();val modelRequests=AtomicInteger();val restarts=AtomicInteger()
    var modelFailure:Throwable?=null;var modelGate:CompletableFuture<Any>?=null
    @Volatile var authorized=true
    @Volatile var settingsServicesConfigured=false
    val observations=mutableListOf<JSONObject>();val proof=JSONObject()
    val runtime:WorkspaceRuntime
    val services:RuntimeServices
    val host:HttpHost
    val api:ManagementApi
    private val servicesHost=object:RuntimeServicesHost {
        override val githubLogin=""
        override fun checkWorkspace(){check(authorized){"Invocation revoked"}}
        override fun configured()=settingsServicesConfigured
        override fun environment(ticket:Ticket?):List<PromptVariable>?=null
        override fun workerSystemPrompt(info:SessionInfo)=""
        override fun modelRetry(sessionId:String?)=emptyMap<String,Any?>()
        override fun modelCatalog(signal:CancelSignal):CompletionStage<ResourceModelCatalog> =
            CompletableFuture.completedFuture(ResourceModelCatalog(null,emptyList(),listOf(mapOf("error" to "No model configured in fixture"))))
        override fun validateRoleModel(role:SessionRole,candidate:RoleModel,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture.failedFuture(IllegalArgumentException("No model configured in fixture"))
        override fun checkAccounts(block:String,candidate:SuperAgentSettings,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture.failedFuture(IllegalStateException("No external accounts in fixture"))
        override fun blockCommands(blocked:List<String>,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture.failedFuture(IllegalStateException("No command shim in fixture"))
        override fun restart(){restarts.incrementAndGet()}
        override fun compareLabels(first:String,second:String)=first.compareTo(second)
        override fun feishuPageSize()=10
        override fun sourceLink(trigger:Trigger,signal:CancelSignal)=CompletableFuture.completedFuture(emptyMap<String,String>())
        override fun readGithub(resource:String,signal:CancelSignal):CompletionStage<Any?> = unavailable()
        override fun readFeishu(ref:ResourceFeishuRef,resource:String,pageSize:Int,signal:CancelSignal):CompletionStage<Any?> = unavailable()
        override fun readPull(number:Long,signal:CancelSignal):CompletionStage<Any> = unavailable()
        override fun claimPull(ticketId:String,pull:Any):String?=error("No GitHub Source installed")
        override fun warn(message:String){}
    }
    init {
        val initial=SuperAgentSettings(policy=PolicyConfig(sources=linkedMapOf(
            "assistant" to SourcePolicy(allowed=listOf(AllowedSender("person"))),
            "roster" to SourcePolicy(allowed=listOf(AllowedSender("old"))))),
            sources=linkedMapOf("ghost" to SourceInstance(true,mapOf("kept" to "original"))))
        runtime=WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,File(directory,"runtime"),initial),this)
        runtime.ready.get(5,TimeUnit.SECONDS)
        services=RuntimeServices(runtime,servicesHost)
        host=object:HttpHost {
            override val store get()=runtime.store
            override val sources get()=runtime.sources
            override val prompts get()=services.prompts
            override val settings get()=services.settings
            override val engine:EngineForPeople get()=runtime.engine
            override val ready get()=runtime.ready
            override val masterId get()=runtime.masterId
            override val machine=HttpMachine(File(directory,"runtime").path,100000,5,15000)
            override val health get()=runtime.board.all
            override val sourceLinks=emptyMap<String,String>()
            override fun configured()=false
            override fun setupState()=SetupState()
            override fun links(channel:ChannelRef)=sources.link(channel,sourceLinks)
            override fun sourcePresentation(id:String)=if(id=="roster")
                SourcePresentation(SourcePolicyPresentation(emptyList(),Localized("名单","Roster"),syncLabel=Localized("同步名单","Sync roster"))) else null
            override fun executorActiveCount()=runtime.executor.activeCount()
            override fun ticketEnvironment(ticket:Ticket)=emptyList<PromptVariable>()
            override fun checkSetup(){servicesHost.checkWorkspace();servicesHost.restart()}
            override fun requestPass()=runtime.passes.request()
            override fun models():CompletionStage<Any> {
                modelFailure?.let{return CompletableFuture.failedFuture(it)}
                return modelGate?:servicesHost.modelCatalog(runtime.lifetime).thenApply{catalog->
                    mapOf("default" to catalog.default,"groups" to emptyList<Any>(),"failures" to catalog.failures)}
            }
            override fun sessionStatus()=services.promptStatus().let{status->
                JSONObject().put("revision",status.revision).put("notificationPending",status.notificationPending)
                    .put("sessions",JSONArray(status.sessions.map{JSONObject().put("sessionId",it.sessionId).put("revision",it.revision)}))}
            override fun contextDelivery(name:String):CompletionStage<String> = runtime.effects.idle(EffectKind.notice).thenCompose {
                runtime.command { if(runtime.effects.pending(EffectKind.notice,name))"pending" else "injected" }
            }
            override fun savePrompts(config:NativeData,baseRevision:Long,invocation:SettingsInvocation)=services.savePrompts(config,baseRevision,"panel",invocation)
            override fun <T> control(invocation:SettingsInvocation,action:()->T):CompletionStage<T> = runtime.command {
                invocation.withCurrent { invocation.signal.ensureActive();invocation.authorize()
                    action().also{invocation.signal.ensureActive();invocation.authorize()} }
            }
        }
        api=ManagementApi(host)
    }
    fun invocation()=SettingsInvocation(CancelSignal()){check(authorized){"Invocation revoked"}}
    fun <T> command(action:()->T)=runtime.command(action).get(5,TimeUnit.SECONDS)
    fun call(method:String,path:String,body:Any?=null,query:Map<String,String> = emptyMap())=
        callRaw(method,path,body?.let(PolicyJson::stringify),query)
    fun callRaw(method:String,path:String,body:String?,query:Map<String,String> = emptyMap()):ApiResponse {
        val response=api.handle(ApiRequest(method,path,query,body),invocation()).toCompletableFuture().get(5,TimeUnit.SECONDS)
        val route=MANAGEMENT_ROUTES.firstOrNull { candidate->
            val p=candidate.substringAfter(' ').split('/');val actual=path.split('/')
            candidate.substringBefore(' ')==method && p.size==actual.size && p.indices.all{p[it].startsWith(':')||p[it]==actual[it]}
        }?:method+" "+path
        observations+=JSONObject().put("route",route).put("method",method).put("path",path).put("query",JSONObject(query))
            .put("status",response.status).put("body",org.json.JSONTokener(response.jsonText()).nextValue())
        return response
    }
    fun ticket():String {
        runtime.receive(Trigger("original","assistant",listOf(ThreadRef("assistant","room/one")),ActorRef("assistant","person"),true,
            instantTime(Instant.now()),"Original request",emptyMap(),addressed="direct")).get(5,TimeUnit.SECONDS)
        return command{runtime.engine.evaluateDue();runtime.engine.decide("original",Outcome.Accept("Work","Original request",
            AssessmentReason.Words("explicit"),name="work")).ticketId!!}
    }
    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)
    override fun configured()=false
    override fun checkWorkspace(workspace:AssistantWorkspaceRef){require(workspace==this.workspace)}
    override fun modelHost(runtime:WorkspaceRuntime)=object:NativeSessionsHost {
        override fun openModel(info:SessionInfo):ModelSession{modelRequests.incrementAndGet();error("No external inference in API fixture")}
        override fun tools(info:SessionInfo,cancellation:CancelSignal):HarnessTools=error("No inference")
        override fun systemPrompt(info:SessionInfo)="API fixture"
        override fun checkActive(info:SessionInfo){check(authorized){"Invocation revoked"}}
    }
    override fun sourceKinds(runtime:WorkspaceRuntime)=listOf(
        SourceKind("assistant",Localized("对话","Chat"),Localized("",""),{it},scope={_,_->ScopeResult(true)}),
        SourceKind("roster",Localized("名单","Roster"),Localized("",""),{it},parsePolicy={it},
            refreshLabels={labelsReads.incrementAndGet();CompletableFuture.completedFuture(mapOf("room" to "Team"))},
            policySync=SourcePolicySync({true},{part,_->syncReads.incrementAndGet();CompletableFuture.completedFuture(part.copy(allowed=listOf(AllowedSender("new","New"))))})))
    override fun directories(runtime:WorkspaceRuntime)=object:WorkspaceDirectories {
        override fun exists(directory:String)=CompletableFuture.completedFuture(false)
        override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit> = unavailable()
    }
    override fun background(runtime:WorkspaceRuntime)=NativeWorkerBackground(runtime.sessions,null,null,runtime.control)
    override fun environment(ticket:Ticket)=emptyMap<String,String>()
    override fun sourceLink(trigger:Trigger)=CompletableFuture.completedFuture(emptyMap<String,String>())
    override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> = unavailable()
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject){}
    override fun close() {
        System.getProperty("superagent.management.evidence")?.let { path->
            File(path).mkdirs()
            File(path,"api-"+name+".json").writeText(JSONObject().put("scenario",name).put("observations",JSONArray(observations)).put("proof",proof).toString(2))
        }
        services.settings.close();runtime.close()
    }
    private fun <T> unavailable():CompletionStage<T> = CompletableFuture.failedFuture(IllegalStateException("Capability is not installed in API fixture"))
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
