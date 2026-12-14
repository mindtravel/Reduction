package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceFeishuRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceCommands
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourcePolicySync
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Startup policy sync: the real Runtime/Settings/Store/SourceRegistry, with only external Source I/O faked. */
class SuperAgentStartupPolicySyncTest {
    @get:Rule val folder=TemporaryFolder()

    @Test fun startupSyncsEveryReadySourceAndContinuesWhenOneFails() {
        StartupSyncFixture(File(folder.root,"startup-sync")).use { h->
            h.runtime.ready.get(8,TimeUnit.SECONDS)
            assertEquals(1,h.calls("good"))
            assertEquals(1,h.calls("bad"))
            val policy=h.runtime.command{h.runtime.store.settings().policy}.get(5,TimeUnit.SECONDS)
            assertEquals(listOf("good-member"),policy.sources.getValue("good").allowed.map{it.id})
            assertEquals("ready",h.runtime.board.all.getValue("sync:good").state)
            assertEquals("1 allowed",h.runtime.board.all.getValue("sync:good").detail)
            assertEquals("error",h.runtime.board.all.getValue("sync:bad").state)
            assertTrue(h.runtime.board.all.getValue("sync:bad").detail.contains("offline"))
            assertEquals(listOf("bad"),h.failedSources())
            assertEquals("ready",h.runtime.board.all.getValue("runtime").state)
            h.runtime.pump().get(5,TimeUnit.SECONDS)
            h.runtime.idle().get(5,TimeUnit.SECONDS)
        }
    }
}

private class StartupSyncFixture(root:File) : WorkspaceRuntimeHost, AutoCloseable {
    private val workspace=AssistantWorkspaceRef("startup-sync","binding-startup-sync")
    private val stateDirectory=File(root,"runtime")
    private val io=Executors.newCachedThreadPool()
    private val goodCalls=AtomicInteger()
    private val badCalls=AtomicInteger()
    private val failed=CopyOnWriteArrayList<String>()
    private val initialSettings=SuperAgentSettings(
        sources=linkedMapOf("good" to SourceInstance(true,emptyMap()),"bad" to SourceInstance(true,emptyMap())),
        policy=PolicyConfig(sources=linkedMapOf(
            "good" to SourcePolicy(extra=linkedMapOf("target" to "chat")),
            "bad" to SourcePolicy(extra=linkedMapOf("target" to "chat")))))
    val runtime=WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,stateDirectory,initialSettings),this)
    fun calls(id:String)=if(id=="good")goodCalls.get() else badCalls.get()
    fun failedSources():List<String> =failed.toList()

    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)
    override fun configured()=true
    override fun checkWorkspace(workspace:AssistantWorkspaceRef){require(workspace==this.workspace)}
    override fun environment(ticket:Ticket)=emptyMap<String,String>()
    override fun sourceLink(trigger:Trigger)=CompletableFuture.completedFuture(emptyMap<String,String>())
    override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> =
        CompletableFuture<String>().also{it.completeExceptionally(IllegalArgumentException("No repository resource in this fixture"))}
    override fun checkedImText(text:String)=text
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject){if(type=="policy.sync_failed")failed.add(data.optString("source"))}

    /** RuntimeServices is built here, as Desktop's Source registration does, so startup sees the Settings service. */
    override fun sourceKinds(runtime:WorkspaceRuntime):List<SourceKind> {
        RuntimeServices(runtime,servicesHost())
        return listOf(
            SourceKind("good",Localized("好","Good"),Localized("",""),{it},parsePolicy={it},
                policySync=SourcePolicySync({(it.extra["target"] as? String)?.isNotEmpty()==true},{part,_->
                    goodCalls.incrementAndGet()
                    CompletableFuture.completedFuture(part.copy(allowed=listOf(AllowedSender("good-member"))))
                })),
            SourceKind("bad",Localized("坏","Bad"),Localized("",""),{it},parsePolicy={it},
                policySync=SourcePolicySync({(it.extra["target"] as? String)?.isNotEmpty()==true},{_,_->
                    badCalls.incrementAndGet()
                    CompletableFuture<SourcePolicy>().also{it.completeExceptionally(IllegalStateException("offline"))}
                })))
    }

    private fun servicesHost()=object:RuntimeServicesHost {
        override val githubLogin=""
        override fun configured()=true
        override fun checkWorkspace()=checkWorkspace(workspace)
        override fun environment(ticket:Ticket?)=emptyList<PromptVariable>()
        override fun workerSystemPrompt(info:SessionInfo)="Startup sync fixture"
        override fun modelRetry(sessionId:String?)=emptyMap<String,Any?>()
        override fun modelCatalog(signal:CancelSignal):CompletionStage<ResourceModelCatalog> =
            CompletableFuture.completedFuture(ResourceModelCatalog(null,emptyList(),emptyList()))
        override fun feishuPageSize()=20
        override fun sourceLink(trigger:Trigger,signal:CancelSignal)=CompletableFuture.completedFuture(emptyMap<String,String>())
        override fun readGithub(resource:String,signal:CancelSignal):CompletionStage<Any?> =failedExternal()
        override fun readFeishu(ref:ResourceFeishuRef,resource:String,pageSize:Int,signal:CancelSignal):CompletionStage<Any?> =failedExternal()
        override fun readPull(number:Long,signal:CancelSignal):CompletionStage<Any> =failedExternal()
        override fun claimPull(ticketId:String,pull:Any):String?=null
        override fun warn(message:String){}
        override fun validateRoleModel(role:SessionRole,candidate:RoleModel,signal:CancelSignal)=CompletableFuture.completedFuture(Unit)
        override fun checkAccounts(block:String,candidate:SuperAgentSettings,signal:CancelSignal)=CompletableFuture.completedFuture(Unit)
        override fun blockCommands(blocked:List<String>,signal:CancelSignal)=CompletableFuture.completedFuture(Unit)
        override fun restart(){}
        override fun compareLabels(first:String,second:String)=first.compareTo(second)
        private fun <T> failedExternal():CompletableFuture<T> =
            CompletableFuture<T>().also{it.completeExceptionally(IllegalArgumentException("No external account in this fixture"))}
    }

    override fun modelHost(runtime:WorkspaceRuntime)=object:NativeSessionsHost {
        override fun openModel(info:SessionInfo):ModelSession=error("No external inference in startup sync fixture")
        override fun tools(info:SessionInfo,cancellation:CancelSignal):HarnessTools=error("No external inference in startup sync fixture")
        override fun systemPrompt(info:SessionInfo)="Startup sync fixture"
        override fun checkActive(info:SessionInfo){}
    }
    override fun directories(runtime:WorkspaceRuntime)=NativeWorkspaceDirectories(object:WorkspaceCommands {
        override fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture<Unit>().also{it.completeExceptionally(IllegalArgumentException("No prepare command in this fixture"))}
        override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture.completedFuture(Unit)
    },io,runtime.control)
    override fun background(runtime:WorkspaceRuntime)=NativeWorkerBackground(runtime.sessions,null,null,runtime.control)

    override fun close() {
        try{runtime.close()}finally{io.shutdownNow();check(io.awaitTermination(5,TimeUnit.SECONDS))}
    }
}
