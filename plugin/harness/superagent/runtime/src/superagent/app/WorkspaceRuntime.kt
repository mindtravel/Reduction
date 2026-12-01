/* Native composition of pinned SuperAgent app/runtime.ts. */
package com.mindtravel.reduction.superagent.app

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.workflow.WorkspaceRef
import com.mindtravel.reduction.data.sqlite.SqliteDatabase
import com.mindtravel.reduction.superagent.core.*
import com.mindtravel.reduction.superagent.executor.*
import com.mindtravel.reduction.superagent.infra.*
import com.mindtravel.reduction.superagent.policy.SettingsPolicy
import com.mindtravel.reduction.superagent.policy.SuperAgentSettings
import com.mindtravel.reduction.superagent.session.*
import com.mindtravel.reduction.superagent.sources.*
import org.json.JSONObject
import java.io.File
import java.lang.Thread as JavaThread
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class WorkspaceRuntimeConfig(val workspace:WorkspaceRef,val stateDirectory:File,
    val initialSettings:SuperAgentSettings,val admissionContextTimeoutMs:Long=15_000,val admissionContextMaxPages:Int=5)

/** Reduction's model/tool, Source I/O, native capability and logging adapters. No alternative task scheduler. */
interface WorkspaceRuntimeHost {
    fun openDatabase(file:File):SqliteDatabase
    fun modelHost(runtime:WorkspaceRuntime):NativeSessionsHost
    fun sourceKinds(runtime:WorkspaceRuntime):List<SourceKind>
    fun directories(runtime:WorkspaceRuntime):WorkspaceDirectories
    fun background(runtime:WorkspaceRuntime):WorkerBackground
    fun stopNativeWork(runtime: WorkspaceRuntime): CompletionStage<Unit> = CompletableFuture.completedFuture(Unit)
    fun configured():Boolean
    fun checkWorkspace(workspace:WorkspaceRef)
    fun environment(ticket:Ticket):Map<String,String>
    fun sourceLink(trigger:Trigger):CompletionStage<Map<String,String>>
    fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String>
    fun checkedImText(text:String):String
    /** Source-specific terminal notices, e.g. upstream pullEndNotices. */
    fun terminalMessages(ticket:Ticket,request:String):List<OutboundMessage>
    fun observe(type:String,data:JSONObject)
}

class WorkspaceRuntime private constructor(
    val config:WorkspaceRuntimeConfig,
    private val host:WorkspaceRuntimeHost,
    private val lease:WorkspaceStateLease,
    val store:Store,
    val inbox:SessionInbox
) : AutoCloseable {
    private val controlThread=AtomicReference<JavaThread>()
    val control:ScheduledExecutorService=Executors.newSingleThreadScheduledExecutor { task->
        JavaThread(task,"superagent-workspace-"+config.workspace.id).apply { isDaemon=true;controlThread.set(this) }
    }
    val lifetime=CancelSignal()
    val board=HealthBoard()
    private val runtimeHealth=board.claim("runtime",Health("starting",""))
    private val closing=AtomicBoolean()
    private val stopped=AtomicReference<CompletableFuture<Unit>?>()
    private val disposers=mutableListOf<AutoCloseable>()
    private var quiet=0
    val masterId:String
    val sources:SourceRegistry
    val effects:Effects
    val sessions:NativeSessions
    val executor:WorkspaceExecutor
    val assessor:MasterAssessor
    val outbox:Outbox
    val engine:Engine
    val passes:Passes
    val ready:CompletableFuture<Unit>
    init {
        val cleanup=mutableListOf<()->Unit>({control.shutdownNow()})
        try {
        if(store.get("settings-revision")==null)store.saveSettings(config.initialSettings)
        masterId=store.get("master-id") as? String ?: ("orchestrator-"+key(lease.directory.path)).also {store.set("master-id",it)}
        sources=SourceRegistry(store::settings,board,checkOutgoing={ message->
            if(message.kind=="reply"&&message.channel.source=="feishu")host.checkedImText(message.text)
        })
        effects=Effects(store,board,control=control)
        cleanup+={effects.close()}
        val modelHost=host.modelHost(this)
        sessions=NativeSessions(inbox,object:NativeSessionsHost by modelHost {
            override fun checkActive(info:SessionInfo) { checkUsable();modelHost.checkActive(info) }
        },control)
        cleanup+={sessions.close()}
        val runtime=this
        executor=WorkspaceExecutor(object:WorkspaceExecutorHost {
            override val store get()=runtime.store
            override val effects get()=runtime.effects
            override val engine:EngineForExecutor get()=runtime.engine
            override val sessions get()=runtime.sessions
            override val control get()=runtime.control
            override val lifetime get()=runtime.lifetime
            override val health=board.claim("worker")
            override val stateDirectory=lease.directory.path
            override val directories=host.directories(runtime)
            override val background=host.background(runtime)
            override fun settings()=store.settings()
            override fun closing()=runtime.closing.get()
            override fun paused()=runtime.paused()
            override fun environment(ticket:Ticket)=host.environment(ticket)
            override fun sourceLink(trigger:Trigger)=host.sourceLink(trigger)
            override fun repliedTo(trigger:Trigger)=sources.repliesTo(trigger)?.let(store.triggers::get)
            override fun resultRelay(ticket:Ticket,state:String,text:String,replyTo:String?)=
                com.mindtravel.reduction.superagent.app.resultRelay(ticket,state,text,replyTo)
            override fun relay(value:WorkerRelay)=runtime.relay(value)
        })
        cleanup+={executor.close()}
        assessor=MasterAssessor(object:MasterAssessorHost {
            override val engine:EngineForMainSession get()=runtime.engine
            override val effects get()=runtime.effects
            override val control get()=runtime.control
            override val admissionContextTimeoutMs=config.admissionContextTimeoutMs
            override val admissionContextMaxPages=config.admissionContextMaxPages
            override fun settings()=store.settings()
            override fun paused()=runtime.paused()
            override fun threadContext(trigger:Trigger)=sources.threadContext(trigger)
            override fun deliver(requestId:String,text:String)=sessions.prompt(masterId,requestId,text,DeliveryMode.Steer)
            override fun candidateCard(candidate:Candidate)=com.mindtravel.reduction.superagent.app.candidateCard(store,sources,candidate,host::sourceLink)
            override fun relatedTickets(tickets:List<Ticket>)=com.mindtravel.reduction.superagent.app.relatedTickets(tickets)
            override fun readRepository(path:String,directory:Boolean,signal:CancelSignal)=host.readRepository(path,directory,signal)
            override fun checkedImText(text:String)=host.checkedImText(text)
        })
        cleanup+={assessor.close()}
        outbox=Outbox(store,effects,sources,::paused)
        engine=Engine(EngineOptions(store,{SettingsPolicy(store.settings(),sources)},sources,assessor,executor,outbox,
            prepareTicket=executor::prepare,emit={event->
                if(quiet==0) {
                    eventNotice(event,store.tickets::get)?.let(::notify)
                    if(event.type in listOf("trigger.received","ticket.resumed","trigger.followup"))
                        (event.data["triggerId"] as? String)?.let{followupNotice(store,sources,it)}?.let(::relay)
                }
                if(event.type=="ticket.ended"&&host.configured()) {
                    (event.data["ticketId"] as? String)?.let(store.tickets::get)?.let{ticket->
                        val request=store.triggers.get(ticket.origin.triggerId)?.text.orEmpty()
                        host.terminalMessages(ticket,request).forEach(outbox::send)
                    }
                }
                // Logging records the committed fact, not a transaction which may still roll back.
                store.afterCommit { host.observe(event.type,JSONObject().put("at",event.at).put("data",JSONObject(event.data))) }
            }))
        passes=Passes(engine::receive,engine::evaluateDue,effects,runtimeHealth,control,host::configured,closing::get,{lifetime.isCancelled})
        effects.handle(EffectKind.relay,EffectOptions(ordered=true)) { value,id->
            sessions.prompt(masterId,id,value.getString("text"),DeliveryMode.Steer)
        }
        effects.handle(EffectKind.notice,EffectOptions(ordered=true)) { value,name->
            if(!sessions.exists(masterId))CompletableFuture.completedFuture(Unit) else {
                val text=value.getJSONObject("value").toString()
                sessions.inject(masterId,"notice:"+name+":"+key(text),text,value.getString("summary"))
            }
        }
        ready=dispatch(check=false) {
            host.checkWorkspace(config.workspace);lease.requireHeld()
            host.sourceKinds(this).forEach { disposers+=sources.register(it) }
            if(!host.configured()) {
                runtimeHealth.set(Health("paused","Waiting for workspace configuration"))
                CompletableFuture.completedFuture(Unit)
            } else {
                executor.install()
                sessions.ensure(SessionInfo(masterId,lease.directory.path,"dsh-superagent orchestrator",SessionRole.orchestrator))
            }
        }.thenCompose{it}.thenComposeAsync({
            if(!closing.get()&&host.configured()) {
                executor.resume()
                if(sessions.needsResume(masterId))sessions.resume(masterId) else CompletableFuture.completedFuture(Unit)
            } else CompletableFuture.completedFuture(Unit)
        },control).thenApplyAsync({
            if(!closing.get()&&host.configured()) {
                passes.start();effects.start();runtimeHealth.set(Health("ready","Orchestrator is ready"))
            }
            Unit
        },control)
        ready.whenComplete { _,failure->if(failure!=null) {
            runtimeHealth.set(Health("error","Runtime initialization failed: "+failure.message))
            stop()
        }}
        } catch(failure:Throwable) {
            for(close in cleanup.asReversed())try{close()}catch(error:Throwable){failure.addSuppressed(error)}
            throw failure
        }
    }
    fun paused()=!host.configured()||store.settings().paused
    private fun checkUsable() {
        check(!closing.get()) { "Orchestrator is stopping" };lease.requireHeld();host.checkWorkspace(config.workspace)
    }
    /** Sources submit facts; model-facing route tools run through mainCommand instead. */
    fun receive(trigger:Trigger):CompletableFuture<String> = command { passes.receive(trigger) }
    /** Source adapters can hold their trusted authorization across the synchronous intake commit. */
    fun <T> receiveFromSource(action: ((Trigger) -> String) -> T): CompletableFuture<T> = command {
        var active = true
        try {
            action { trigger ->
                check(JavaThread.currentThread() === controlThread.get() && active) { "Source intake callback is no longer active" }
                passes.receive(trigger)
            }
        } finally {
            active = false
        }
    }
    fun <T> mainCommand(action:(EngineForMainSession)->T):CompletableFuture<T> = command {
        try { quietly{action(engine)} } finally { passes.request() }
    }
    fun <T> quietly(action:()->T):T {
        check(JavaThread.currentThread()===controlThread.get()) { "Quiet Engine commands belong to the workspace control thread" }
        quiet++
        try{return action()}finally{quiet--}
    }
    fun <T> peopleCommand(action:(EngineForPeople)->T):CompletableFuture<T> = command { action(engine).also{passes.request()} }
    fun relay(value:WorkerRelay) { effects.enqueue(EffectKind.relay,value.id,JSONObject().put("text",value.text)) }
    fun notify(value:RuntimeNotice) { effects.enqueue(EffectKind.notice,value.name,JSONObject().put("value",value.value).put("summary",value.summary)) }
    /** Presentation metadata shares the result's commit and stays outside the Core wire record. */
    internal fun replyFromMain(request: ReplyRequest): Reply = store.atomic {
        val reply = engine.reply(request)
        if (request.purpose=="result" && reply.status=="pending") store.set("result-presentation:"+reply.id, true)
        reply
    }
    fun isResultReply(message: OutboundMessage): Boolean =
        message.kind=="reply" && store.get("result-presentation:"+message.id)==true
    fun pump():CompletableFuture<Unit> = command { passes.pump() }.thenCompose{it}
    fun idle():CompletableFuture<Unit> = passes.idle()
    fun stop():CompletableFuture<Unit> {
        val result=CompletableFuture<Unit>()
        while(true) {
            val previous=stopped.get()
            if(previous!=null && (!previous.isCompletedExceptionally || control.isShutdown))return previous
            if(stopped.compareAndSet(previous,result))break
        }
        closing.set(true)
        dispatch(check=false) {
            val passesStopped=passes.stop()
            val effectsStopped=effects.drain()
            // Keep abort and queue settlement on the same serial loop. An abort
            // must not race into a retry before Effects knows it is draining.
            lifetime.cancel()
            assessor.stop()
            // Start all cancellation paths before awaiting any one of them: a
            // model tool may itself be waiting for a job or child session.
            val work=listOf(passesStopped,executor.shutdown().toCompletableFuture(),effectsStopped,sessions.shutdown(),
                host.stopNativeWork(this).toCompletableFuture())
            CompletableFuture.allOf(*work.toTypedArray())
        }.thenCompose{it}.thenComposeAsync({executor.whenStopped()},control).whenCompleteAsync({_,failure->
            if(failure!=null) {
                runtimeHealth.set(Health("error","Native workspace resources did not confirm shutdown: "+failure.message))
                result.completeExceptionally(failure)
                return@whenCompleteAsync
            }
            var error:Throwable?=failure
            fun clean(action:()->Unit):Boolean = try{action();true}catch(problem:Throwable){
                if(error==null)error=problem else error!!.addSuppressed(problem);false
            }
            fun unconfirmed():Boolean {
                val problem=error ?: return false
                runtimeHealth.set(Health("error","Native workspace cleanup did not confirm exit: "+problem.message))
                result.completeExceptionally(problem)
                return true
            }
            clean{executor.close()};clean{sessions.close()};clean{effects.close()}
            for(dispose in disposers.asReversed().toList())if(clean{dispose.close()})disposers.remove(dispose)
            if(unconfirmed())return@whenCompleteAsync
            clean{inbox.close()};if(unconfirmed())return@whenCompleteAsync
            clean{store.close()};if(unconfirmed())return@whenCompleteAsync
            clean{lease.close()};if(unconfirmed())return@whenCompleteAsync
            control.shutdown()
            result.complete(Unit)
        },control)
        return result
    }
    override fun close() {
        check(JavaThread.currentThread()!==controlThread.get()) { "Await stop asynchronously on the workspace control thread" }
        stop().join()
    }
    fun <T> command(action:()->T):CompletableFuture<T> = dispatch(true,action)
    private fun <T> dispatch(check:Boolean,action:()->T):CompletableFuture<T> {
        val result=CompletableFuture<T>()
        try{control.execute{try{if(check)checkUsable();result.complete(action())}catch(failure:Throwable){result.completeExceptionally(failure)}}}
        catch(failure:Throwable){result.completeExceptionally(failure)}
        return result
    }
    companion object {
        fun open(config:WorkspaceRuntimeConfig,host:WorkspaceRuntimeHost):WorkspaceRuntime {
            host.checkWorkspace(config.workspace)
            val lease=WorkspaceStateLease.acquire(config.stateDirectory)
            var store:Store?=null;var inbox:SessionInbox?=null
            try {
                store=Store(host.openDatabase(lease.directory.resolve("orchestrator.sqlite")))
                inbox=SessionInbox(host.openDatabase(lease.directory.resolve("sessions.sqlite")))
                return WorkspaceRuntime(config,host,lease,store,inbox)
            } catch(failure:Throwable) {
                try{inbox?.close()}catch(closing:Throwable){failure.addSuppressed(closing)}
                try{store?.close()}catch(closing:Throwable){failure.addSuppressed(closing)}
                try{lease.close()}catch(closing:Throwable){failure.addSuppressed(closing)}
                throw failure
            }
        }
    }
}
