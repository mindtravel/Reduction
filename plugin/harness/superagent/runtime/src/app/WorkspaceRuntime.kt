/* Native composition of pinned SuperAgent app/runtime.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceRef
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForExecutor
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForMainSession
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForPeople
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineOptions
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Reply
import com.mindtravel.reduction.plugin.harness.superagent.core.ReplyRequest
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.reasonText
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerRelay
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceExecutor
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceExecutorHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.TextLimits
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SettingsPolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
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
    /** Installed by RuntimeServices so startup can sync Source policy through the single Settings service. */
    private val installedSettings=AtomicReference<RuntimeSettings?>()
    private var quiet=0
    private data class ReplyObligation(val ticketId:String,var relayId:String,var attempts:Int=0,var notified:Boolean=false)
    private val replyObligations=linkedMapOf<String,ReplyObligation>()
    private val maximumReplyRetries=2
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
        sessions.subscribe(object:NativeSessionListener {
            override fun idle(sessionId:String,cancelled:Boolean) {
                if(sessionId==masterId&&!cancelled)replyTurnEnded()
            }
        })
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
                com.mindtravel.reduction.plugin.harness.superagent.runtime.app.resultRelay(ticket,state,text,replyTo)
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
            override fun candidateCard(candidate:Candidate)=com.mindtravel.reduction.plugin.harness.superagent.runtime.app.candidateCard(store,sources,candidate,host::sourceLink)
            override fun relatedTickets(tickets:List<Ticket>)=com.mindtravel.reduction.plugin.harness.superagent.runtime.app.relatedTickets(tickets)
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
                if(event.type=="ticket.ended") {
                    (event.data["ticketId"] as? String)?.let(store.tickets::get)?.let{ticket->
                        terminalMessage(ticket)?.let(outbox::send)
                        if(host.configured()) {
                            val request=store.triggers.get(ticket.origin.triggerId)?.text.orEmpty()
                            host.terminalMessages(ticket,request).forEach(outbox::send)
                        }
                    }
                }
                if(event.type=="decision.recorded") {
                    (event.data["decisionId"] as? String)?.let(store.decisions::get)?.let(::declineMessage)?.let(outbox::send)
                }
                // Logging records the committed fact, not a transaction which may still roll back.
                store.afterCommit { host.observe(event.type,JSONObject().put("at",event.at).put("data",JSONObject(event.data))) }
            }))
        passes=Passes(engine::receive,engine::evaluateDue,effects,runtimeHealth,control,host::configured,closing::get,{lifetime.isCancelled})
        effects.handle(EffectKind.relay,EffectOptions(ordered=true)) { value,id->
            sessions.prompt(masterId,id,value.getString("text"),DeliveryMode.Steer).thenApply {
                recordRelayDelivery(id,value.optString("ticketId").takeIf(String::isNotEmpty))
            }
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
            val settings=installedSettings.get()
            if(!closing.get()&&host.configured()&&settings!=null) syncSourcePolicies(settings)
            else CompletableFuture.completedFuture(Unit)
        },control).thenComposeAsync({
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
    internal fun attachSettings(settings:RuntimeSettings) { installedSettings.set(settings) }
    /** Pinned app/runtime.ts:208-217 syncs every syncable Source after session ensure and before executor.resume/passes.start. */
    private fun syncSourcePolicies(settings:RuntimeSettings):CompletableFuture<Unit> {
        // sync() records its own failure in health; startup proceeds even when one Source cannot be read.
        val ids=try{settings.syncable()}catch(failure:Throwable){host.observe("policy.sync_failed",
            JSONObject().put("message",failure.message.orEmpty()));emptyList()}
        var chain=CompletableFuture.completedFuture(Unit)
        for(id in ids) chain=chain.thenCompose{
            if(closing.get()) CompletableFuture.completedFuture(Unit) else
                settings.sync(id,SettingsInvocation(lifetime){lifetime.ensureActive()}).handle { _,failure->
                    if(failure!=null) host.observe("policy.sync_failed",JSONObject().put("source",id)
                        .put("message",unwrap(failure).message.orEmpty()))
                    Unit
                }
        }
        return chain
    }
    private fun unwrap(error:Throwable):Throwable =
        if((error is CompletionException||error is ExecutionException)&&error.cause!=null)unwrap(error.cause!!) else error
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
    fun relay(value:WorkerRelay) { effects.enqueue(EffectKind.relay,value.id,JSONObject()
        .put("text",value.text).also{payload->if(value.ready&&value.ticketId!=null)payload.put("ticketId",value.ticketId)}) }
    fun notify(value:RuntimeNotice) { effects.enqueue(EffectKind.notice,value.name,JSONObject().put("value",value.value).put("summary",value.summary)) }
    private fun recordRelayDelivery(relayId:String,ticketId:String?) {
        if(ticketId==null||closing.get())return
        synchronized(replyObligations) {
            val current=replyObligations[ticketId]
            if(current==null||current.notified)replyObligations[ticketId]=ReplyObligation(ticketId,relayId)
            else current.relayId=relayId
        }
        host.observe("delivery.owed",JSONObject().put("ticketId",ticketId).put("relay",relayId).put("edge","D10a"))
    }
    private fun clearReplyObligation(ticketId:String) {
        val removed=synchronized(replyObligations){replyObligations.remove(ticketId)}
        if(removed!=null)host.observe("delivery.replied",JSONObject().put("ticketId",ticketId).put("edge","D10b"))
    }
    /** A main turn ended: retry a missing result reply a bounded number of times, then notify the conversation. */
    private fun replyTurnEnded() {
        if(closing.get()||paused())return
        val retries=mutableListOf<Triple<String,String,Int>>()
        val failures=mutableListOf<Pair<String,String>>()
        synchronized(replyObligations) {
            for(obligation in replyObligations.values) {
                if(obligation.notified)continue
                if(obligation.attempts<maximumReplyRetries) {
                    obligation.attempts++
                    retries.add(Triple(obligation.ticketId,obligation.relayId,obligation.attempts))
                } else {
                    obligation.notified=true
                    failures.add(obligation.ticketId to obligation.relayId)
                }
            }
        }
        for((ticketId,relayId,attempt) in retries) {
            val edge=if(attempt==1)"D10c" else "D10e"
            host.observe("delivery.retry",JSONObject().put("ticketId",ticketId).put("attempt",attempt)
                .put("maximumAttempts",maximumReplyRetries).put("edge",edge))
            val reminder=JSONObject().put("kind","delivery_reminder").put("ticket_id",ticketId)
                .put("attempt",attempt).put("maximum_attempts",maximumReplyRetries)
                .put("text","工单 $ticketId 的结果已经就绪，但还没有回到用户对话。请立即调用 orchestrator_reply：purpose 使用 result，ticket_id 使用 $ticketId，把面向用户的交付结果发回原对话；不要只用普通文字回复。")
            sessions.prompt(masterId,"delivery-reminder:$ticketId:$relayId:$attempt",reminder.toString(),DeliveryMode.Steer)
                .whenComplete { _,failure->if(failure!=null)host.observe("delivery.retry_failed",JSONObject()
                    .put("ticketId",ticketId).put("attempt",attempt).put("message",failure.message.orEmpty())) }
        }
        for((ticketId,relayId) in failures) {
            host.observe("delivery.failed",JSONObject().put("ticketId",ticketId).put("attempts",maximumReplyRetries).put("edge","D10f"))
            store.tickets.get(ticketId)?.let{deliveryFailureMessage(it,relayId)}?.let(outbox::send)
        }
    }
    private fun deliveryFailureMessage(ticket:Ticket,relayId:String):OutboundMessage? {
        val channel=conversationChannel(ticket) ?: return null
        return OutboundMessage(key("delivery-obligation",ticket.id,relayId),channel,
            "交付失败：工单 ${ticket.id} 的结果已经就绪，但主管连续 $maximumReplyRetries 次没有把它发回这条对话。结果仍保存在工作区，可打开工单查看。",
            "delivery-failed",ticket.id)
    }
    /** Presentation metadata shares the result's commit and stays outside the Core wire record. */
    internal fun replyFromMain(request: ReplyRequest, fullReport: Boolean? = null): Reply = store.atomic {
        // An oversized body cannot be a brief, even when an adapter supplied false.
        val brief = fullReport == false && TextLimits.wordCount(request.text) <= TextLimits.IM_WORDS
        val resultTicket = if (request.purpose == "result")
            request.ticketId?.let(store.tickets::get) ?: request.triggerId?.let { key ->
                store.tickets.list().singleOrNull { it.origin.triggerId == key || it.inputs.any { input -> input.triggerId == key } }
            } else null
        val ticket = if (request.purpose == "result" && !brief) resultTicket else null
        val assignment = ticket?.let(::latestAssignment)
        val report = assignment?.report?.takeIf { it.state == "ready" }
        val source = ticket?.let { store.triggers.get(it.origin.triggerId)?.channel ?: it.channels.firstOrNull() }
        val localResult = report != null && source != null && source.source == "assistant" &&
            sources.kind("assistant")?.channel?.supportsFullReport(source) == true
        if (fullReport == true) require(localResult) { "A full report needs a ready Ticket in its originating desktop conversation" }
        if (localResult) {
            requireNotNull(ticket); requireNotNull(assignment); requireNotNull(report)
            request.triggerId?.let { key ->
                require(store.triggers.get(key) != null && (ticket.origin.triggerId == key || ticket.inputs.any { it.triggerId == key })) {
                    "Report request belongs to another Ticket"
                }
            }
            val ref = WorkspaceResultRef("superagent", config.workspace, "ticket/${ticket.id}/report/${assignment.id}")
            val digest = reportDigest(report.summary)
            // Every proposed result fragment for this version resolves to the same Core receipt.
            val reply = engine.reply(request.copy(ticketId=ticket.id, triggerId=null,
                text="完整报告 · ${ticket.id} · ${assignment.id} · $digest"))
            val storageKey = "conversation-full-report:"+reply.id
            if (store.get(storageKey) == null) {
                val supplied = if (fullReport == true) try {
                    host.checkedImText(request.text.trim()).takeIf(String::isNotBlank)
                } catch (_: IllegalArgumentException) { null } else null
                val envelope = JSONObject().put("reference",ref.toJson()).put("sha256",digest)
                    .put("caption",supplied ?: reportExcerpt(report.summary)).put("captionProvided",supplied != null)
                store.set(storageKey,envelope.toString())
            }
            resultTicket?.let{ticket->store.afterCommit{clearReplyObligation(ticket.id)}}
            return@atomic reply
        }
        val reply = engine.reply(request)
        resultTicket?.let{ticket->store.afterCommit{clearReplyObligation(ticket.id)}}
        if (request.purpose=="result" && reply.status=="pending") store.set("result-presentation:"+reply.id, true)
        reply
    }
    /** Called under the current conversation delivery authorization and without switching threads. */
    fun deliveredReport(message: OutboundMessage): JSONObject? = store.atomic {
        val encoded = store.get("conversation-full-report:"+message.id) as? String ?: return@atomic null
        val envelope = JSONObject(encoded)
        val ref = WorkspaceResultRef.fromJson(envelope.getJSONObject("reference"))
        val path = ref.resource.split('/')
        require(message.kind == "reply" && message.channel.source == "assistant" &&
            ref.harnessId == "superagent" && ref.workspace == config.workspace &&
            path.size == 4 && path[0] == "ticket" && path[1] == message.ticketId && path[2] == "report")
        val ticket = requireNotNull(store.tickets.get(path[1]))
        val source = store.triggers.get(ticket.origin.triggerId)?.channel ?: ticket.channels.firstOrNull()
        require(source == message.channel) { "Report conversation changed" }
        val report = requireNotNull(ticket.assignments.singleOrNull { it.id == path[3] }?.report)
        require(report.state == "ready" && reportDigest(report.summary) == envelope.getString("sha256")) {
            "The referenced Assignment report version has changed"
        }
        envelope.put("text",report.summary).also { if (!it.has("caption")) it.put("caption",reportExcerpt(report.summary)) }
    }
    fun isFullReport(message: OutboundMessage): Boolean =
        message.kind == "reply" && store.get("conversation-full-report:"+message.id) is String

    private fun reportHeading(line: String): Boolean = line.startsWith('#') || line.startsWith("来源") ||
        line.startsWith("参考链接") || line.startsWith("http") || line.startsWith("---") ||
        Regex("""^(?:\*\*.+?\*\*|__.+?__)\s*(?:[（(][^（）()]+[）)])?\s*$""").matches(line) ||
        Regex("""^(?:日期[:：]\s*)?\d{4}[-年/.]\d{1,2}[-月/.]\d{1,2}日?\s*$""").matches(line)

    fun isReportSummary(report: String, summary: String): Boolean {
        val caption = summary.trim().replace(Regex("""[#*_]"""), "").trim()
        return caption.isNotEmpty() && !reportHeading(summary.trim()) && report.lineSequence().map(String::trim)
            .filter(::reportHeading).none { it.replace(Regex("""[#*_]"""), "").trim() == caption }
    }

    private fun reportExcerpt(text: String): String {
        val first = text.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() && !reportHeading(it) }
            ?: return "报告已保存，请打开正文查看。"
        val length = first.codePointCount(0,first.length)
        return if (length <= 88) first else first.substring(0,first.offsetByCodePoints(0,88)) + "……"
    }

    private fun reportDigest(text: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun isResultReply(message: OutboundMessage): Boolean =
        message.kind=="reply" && store.get("result-presentation:"+message.id)==true

    private fun terminalMessage(ticket:Ticket):OutboundMessage? {
        if(ticket.ended?.outcome!="failed")return null
        val channel=conversationChannel(ticket) ?: return null
        val report=ticket.assignments.lastOrNull{it.report!=null}?.report?.summary.orEmpty()
        val reason=ticket.ended?.reason?.takeIf{it.isNotBlank()} ?: report.ifBlank{"任务执行失败"}
        return OutboundMessage(key("terminal-failed",ticket.id),channel,"失败：${reason.take(1500)}","failed",ticket.id)
    }

    private fun declineMessage(decision:Decision):OutboundMessage? {
        if(decision.kind!="ignore")return null
        if(decision.reason.any{it.code in NON_DECLINES})return null
        val trigger=decision.triggerIds.firstNotNullOfOrNull{store.triggers.get(it)} ?: return null
        val channel=trigger.channel?.takeIf{it.source=="assistant"} ?: return null
        val reason=reasonText(decision.reason).ifBlank{"主管不受理"}
        return OutboundMessage(key("terminal-declined",decision.id),channel,"未受理：${reason.take(1500)}","declined",decision.ticketId)
    }

    private fun conversationChannel(ticket:Ticket):ChannelRef? {
        val source=store.triggers.get(ticket.origin.triggerId)?.channel
        return (source ?: ticket.channels.firstOrNull())?.takeIf{it.source=="assistant"}
    }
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
        private val NON_DECLINES = setOf("startedTicket", "acceptedBefore", "routed", "stopNotExplicit",
            "stopUnknown", "policyChanged")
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
