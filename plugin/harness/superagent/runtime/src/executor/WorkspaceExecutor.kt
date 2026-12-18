/* Kotlin port of pinned SuperAgent executor/dsh.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.executor

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectOptions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Later
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.triggerCard
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketInput
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.record
import com.mindtravel.reduction.plugin.harness.superagent.core.runningAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.said
import com.mindtravel.reduction.plugin.harness.superagent.core.waitsForPerson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WholeTaskTurn
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.*

private const val WHOLE_TASK_NO_RESULT="Error: the worker's program ended its turn without a result. Look at the program's own record of the task before retrying."

/** Core Executor port, preserving upstream launch/delivery/recovery/background behavior. */
class WorkspaceExecutor(private val host:WorkspaceExecutorHost,private val timing:ExecutorTiming=ExecutorTiming()):com.mindtravel.reduction.plugin.harness.superagent.core.Executor,AutoCloseable {
    private data class Left(val jobs:MutableSet<String> = linkedSetOf(),val collect:CancelSignal=CancelSignal())
    private val transient=mutableMapOf<String,Int>()
    private val resuming=mutableSetOf<String>()
    private val settling=mutableMapOf<String,CancelSignal>()
    private val stopping=mutableMapOf<String,CompletionStage<Unit>>()
    private val left=mutableMapOf<String,Left>()
    private val personal=mutableMapOf<String,String>()
    private val timers=mutableSetOf<ScheduledFuture<*>>()
    private var subscription:AutoCloseable?=null
    private var disposed=false
    private var shutdownObserved:CompletionStage<Unit>?=null
    private var shutdownStopped:CompletionStage<Unit>?=null
    private val slots=WorkerSlots({host.store.tickets.open().filter(::running).map {it.id}},{host.settings().executor.maxWorkers})
    init {
        host.effects.handle(EffectKind.launch,EffectOptions(limit={if(host.paused())0 else slots.launches()},retryInitialMs=5000,retryMaximumMs=300000)) { payload,_->
            launchQueued(payload.getString("ticketId"),payload.getString("assignmentId"))
        }
        host.effects.handle(EffectKind.delivery,EffectOptions(limit={if(host.paused())0 else 4},quiet=true)) { payload,_->deliverQueued(payload.getString("ticketId")) }
    }
    fun prepare(ticket:Ticket,outcome:Outcome.Accept):Ticket =
        ticket.copy(execution=ticketExecution(ticket,outcome,host.settings(),host.taskRoot))
    override fun start(ticket:Ticket,assignment:Assignment) {
        host.effects.enqueue(EffectKind.launch,assignment.id,JSONObject().put("ticketId",ticket.id).put("assignmentId",assignment.id))
    }
    override fun deliver(ticket:Ticket,assignment:Assignment) {host.effects.enqueue(EffectKind.delivery,ticket.id,JSONObject().put("ticketId",ticket.id))}
    private fun launchQueued(ticketId:String,assignmentId:String):CompletionStage<Unit> {
        val ticket=host.store.tickets.get(ticketId);val assignment=ticket?.let(::latestAssignment)
        if(ticket==null||!liveTicket(ticket)||assignment?.id!=assignmentId||assignment.state!="pending")return completedExecutor(Unit)
        slots.reserve(ticketId,StartKind.launch)
        return attemptExecutor { launch(ticket,assignment) }.handleAsync({_,failure->
            try {
                if(failure==null)transient.remove("launch:$assignmentId") else {
                    val error=unwrapExecutorFailure(failure)
                    if(host.closing()||error is Later)throw error
                    if(error !is PrepareFailed && retries("launch:$assignmentId",error))throw error
                    launchFailed(ticketId,assignmentId,error)
                };Unit
            } finally {slots.free(ticketId)}
        },host.control)
    }
    private fun launch(ticket:Ticket,assignment:Assignment):CompletionStage<Unit> {
        fun current():Boolean {
            check(!host.closing()) {"dsh-superagent is stopping"}
            if(host.paused())throw Later("Processing is paused")
            val stored=host.store.tickets.get(ticket.id)
            return stored!=null&&liveTicket(stored)&&latestAssignment(stored)?.id==assignment.id
        }
        if(!current())return completedExecutor(Unit)
        val source=host.store.triggers.get(ticket.origin.triggerId)
        val workspace=ticket.execution?.directory.orEmpty()
        val sessionId=workerSessionId(ticket.id)
        return host.directories.exists(workspace).thenComposeAsync({exists->
            if(!current())return@thenComposeAsync completedExecutor(Unit)
            if (exists) host.directories.verifyExisting(workspace, host.lifetime)
            else host.directories.prepare(workspace, host.settings().executor.prepare.trim(), host.environment(ticket), host.lifetime, timing.prepareTimeoutMs)
        },host.control).thenComposeAsync({
            if(!current())completedExecutor(Unit) else host.sessions.ensure(SessionInfo(sessionId,workspace,ticket.title,SessionRole.worker))
        },host.control).thenComposeAsync({
            if(!current())completedExecutor(Unit) else stopped(ticket.id)
        },host.control).thenComposeAsync({
            if(!current())return@thenComposeAsync completedExecutor(Unit)
            var removed:CompletionStage<Unit> = completedExecutor(Unit)
            for(id in host.store.tickets.get(ticket.id)?.undelivered.orEmpty())removed=removed.thenComposeAsync({host.sessions.removePending(sessionId,host.sessions.promptedId(id))},host.control)
            removed.thenComposeAsync({
                val first="assignment:${ticket.id}";val later=ticket.assignments.size>1
                (if(later)host.sessions.holds(sessionId,first) else completedExecutor(false)).thenComposeAsync({told->
                    if(!current())return@thenComposeAsync completedExecutor(Unit)
                    (if(told||source==null)completedExecutor(null) else triggerCard(ticket,source.id)).thenComposeAsync({card->
                        if(!current())return@thenComposeAsync completedExecutor(Unit)
                        val text=JSONObject().put("ticket_id",ticket.id)
                        if(told)text.put("assignment",ticket.assignments.size) else {
                            text.put("title",ticket.title)
                            val brief=capped(ticket.execution?.assignment.orEmpty(),ASSIGNMENT_CHARS,"ticket/${ticket.id}/assignment")
                            if(brief.getString("text").isNotEmpty())text.put("assignment",brief.getString("text"))
                            if(brief.has("read"))text.put("assignment_chars",brief.getInt("chars")).put("assignment_read",brief.getString("read"))
                            val deliverables=host.store.ticketDeliverables(ticket.id)
                            if(deliverables.isNotEmpty()) {
                                text.put("deliverables",JSONArray(deliverables))
                                host.deliverableGuide(deliverables)?.takeIf(String::isNotBlank)?.let { text.put("deliverable_format",it) }
                            }
                            if(card!=null)text.put("trigger",card)
                            val batch=ticket.origin.triggerIds.filter {it!=ticket.origin.triggerId}.mapNotNull(host.store.triggers::get).map(::batchLine)
                            if(batch.isNotEmpty())text.put("batch",JSONArray(batch))
                        }
                        if(ticket.assignments.getOrNull(ticket.assignments.size-2)?.endedReason=="retried")text.put("note",RETRIED)
                        val requestId=if(later)"assignment:${ticket.id}:${assignment.id}" else first
                        host.sessions.prompt(sessionId,requestId,jsonText(text),DeliveryMode.Queue,
                            authorize={check(current()){"Launch authorization changed before worker delivery"}},
                            accepted={host.engine.assignmentStarted(ticket.id,assignment.id)}).thenApplyAsync({host.engine.assignmentStarted(ticket.id,assignment.id);Unit},host.control)
                    },host.control)
                },host.control)
            },host.control)
        },host.control)
    }
    private fun deliverQueued(ticketId:String):CompletionStage<Unit> = stopped(ticketId).thenComposeAsync({
        val first=host.store.tickets.get(ticketId);val target=first?.takeIf(::liveTicket)?.let(::runningAssignment)
        if(first==null||target==null||first.undelivered.isEmpty())return@thenComposeAsync completedExecutor(Unit)
        var woken=false
        fun next():CompletionStage<Unit> {
            val ticket=host.store.tickets.get(ticketId);val assignment=ticket?.takeIf(::liveTicket)?.let(::runningAssignment);val inputId=ticket?.undelivered?.firstOrNull()
            if(ticket==null||assignment==null||inputId==null)return completedExecutor(Unit)
            val sessionId=workerSessionId(ticketId)
            if(!woken&&!running(ticket)){
                val person=ticket.undelivered.any {id->fromPerson(ticket.inputs.find {it.id==id})}
                slots.reserve(ticketId,if(person)StartKind.person else StartKind.wake);woken=true
            }
            val input=ticket.inputs.find {it.id==inputId}
            val ensured=if(host.sessions.exists(sessionId))completedExecutor(Unit) else
                host.sessions.ensure(SessionInfo(sessionId,ticket.execution?.directory.orEmpty(),ticket.title,SessionRole.worker))
            val delivery=ensured.thenComposeAsync({if(input==null)completedExecutor(Unit) else deliverInput(ticket,assignment,input)},host.control)
            return delivery.handleAsync({_,failure->
                if(failure!=null){
                    val error=unwrapExecutorFailure(failure)
                    if(host.closing()||error is Later)throw error
                    val current=host.store.tickets.get(ticketId)
                    if(current==null||!liveTicket(current)||runningAssignment(current)?.id!=assignment.id)return@handleAsync false
                    host.engine.deliveryFailed(ticketId,assignment.id,errorText(error));throw error
                };true
            },host.control).thenComposeAsync({sent->
                if(!sent)completedExecutor(Unit) else {host.engine.inputsDelivered(ticketId,assignment.id,listOf(inputId));next()}
            },host.control)
        }
        attemptExecutor(::next).whenCompleteAsync({_,_->if(woken)slots.free(ticketId)},host.control)
    },host.control)
    private fun deliverInput(ticket:Ticket,assignment:Assignment,input:TicketInput):CompletionStage<Unit> {
        fun live(){
            val current=host.store.tickets.get(ticket.id)
            check(current!=null&&liveTicket(current)&&runningAssignment(current)?.id==assignment.id){"The ticket ended or another Assignment took it over"}
            if(stopping.containsKey(ticket.id))throw Later("The worker's background work is stopping")
        }
        live()
        return (if(input.kind=="trigger")triggerCard(ticket,input.triggerId!!,input.note) else completedExecutor(null)).thenComposeAsync({card->
            val message=inputMessage(input,card) ?: return@thenComposeAsync completedExecutor(Unit)
            val text=if(message.length>ASSIGNMENT_CHARS)jsonText(capped(message,ASSIGNMENT_CHARS,inputResource(ticket.id,input.id))) else message
            host.sessions.prompt(workerSessionId(ticket.id),input.id,text,DeliveryMode.Steer,authorize=::live)
        },host.control)
    }
    private fun triggerCard(ticket:Ticket,triggerId:String,note:String?=null):CompletionStage<JSONObject?> {
        val trigger=host.store.triggers.get(triggerId) ?: return completedExecutor(null)
        val parent=host.repliedTo(trigger)
        val seen=parent!=null&&(parent.id==ticket.origin.triggerId||ticket.inputs.any {it.kind=="trigger"&&it.triggerId==parent.id})
        return host.sourceLink(trigger).thenApplyAsync({link->triggerMessage(trigger,link,note,if(seen)null else parent)},host.control)
    }
    override fun stop(ticket:Ticket,assignment:Assignment,reason:String){
        transient.remove(assignment.id);transient.remove("launch:${assignment.id}")
        val report=assignment.report
        val busy=!assignment.deliveredAt.isNullOrEmpty()&&report!=null&&assignment.deliveredAt!!>=report.at
        val ownTurn=(report?.state=="ready"||report?.state=="dropped")&&!busy
        val sessionId=workerSessionId(ticket.id)
        val ended=!liveTicket(ticket)
        host.store.afterCommit {
            settling[ticket.id]?.cancel()
            if(!ownTurn)host.sessions.cancel(sessionId,false)
            stopWork(ticket.id,reason,release=ended)
            left.remove(ticket.id)?.collect?.cancel();personal.remove(ticket.id)
        }
    }
    private fun stopWork(ticketId:String,reason:String,keepInbox:Boolean=false,release:Boolean=false){
        val sessionId=workerSessionId(ticketId)
        val background=attemptExecutor {host.background.stopBackground(sessionId,reason,keepInbox)}
        // Native model/tool calls can still be unwinding after cancel. Their actual
        // return is part of the native stop barrier, including synchronous shell I/O.
        val turn=if(host.sessions.exists(sessionId))host.sessions.whenIdle(sessionId) else completedExecutor(Unit)
        val closed=CompletableFuture.allOf(background.toCompletableFuture(),turn.toCompletableFuture()).thenApply {Unit}
        track(ticketId,if(release)closed.thenCompose {host.sessions.release(sessionId)} else closed)
    }
    private fun track(ticketId:String,stop:CompletionStage<Unit>){
        val previous=stopping[ticketId]
        val joined=settledExecutor(listOfNotNull(previous,stop))
        stopping[ticketId]=joined
        joined.whenCompleteAsync({_,_->if(stopping[ticketId]===joined)stopping.remove(ticketId)},host.control)
        background(stop)
    }
    private fun stopped(ticketId:String):CompletionStage<Unit> = stopping[ticketId]?.let {until(it,host.control,host.lifetime).thenApply {Unit}} ?: completedExecutor(Unit)
    /** Confirms the worker process and its background work actually exited before a stop is reported complete. */
    fun whenStopped(ticketId:String):CompletionStage<Unit> = stopping[ticketId]?.thenApply { Unit } ?: completedExecutor(Unit)
    fun shutdown():CompletionStage<Unit> {
        shutdownObserved?.let {return until(it,host.control,ms=timing.shutdownStopMs).thenApply {Unit}}
        val agents=host.store.tickets.list().map {workerSessionId(it.id)}.filter(host.sessions::exists)
        val stops=agents.map {attemptExecutor {host.background.stopBackground(it,"dsh-superagent stopped",true)}}
        val failures=mutableListOf<Throwable>()
        fun observe(work:CompletionStage<Unit>):CompletionStage<Unit> = work.handleAsync({_,failure->
            if(failure!=null)failures.add(unwrapExecutorFailure(failure));Unit
        },host.control)
        val ended=settledExecutor(stops.map(::observe)).thenComposeAsync({
            left.values.forEach {it.collect.cancel()}
            val running=agents.filter(host.sessions::running)
            running.forEach {host.sessions.cancel(it,true)}
            settledExecutor(running.map {observe(host.sessions.whenIdle(it))})
        },host.control)
        shutdownObserved=ended
        shutdownStopped=ended.thenApplyAsync({
            if(failures.isNotEmpty())throw IllegalStateException("Worker resource shutdown did not confirm every resource stopped").also {e->failures.forEach(e::addSuppressed)}
            Unit
        },host.control)
        return until(ended,host.control,ms=timing.shutdownStopMs).thenApply {Unit}
    }
    /** Native resource owner barrier; unlike shutdown() it never succeeds merely because its observation window expired. */
    fun shutdownQuiescence():CompletionStage<Unit> = checkNotNull(shutdownStopped) {"Call shutdown before observing native resource quiescence"}
    fun whenStopped():CompletionStage<Unit> = shutdownQuiescence()
    fun activeCount():Int=host.store.tickets.open().count(::running)
    private fun running(ticket:Ticket):Boolean=runningAssignment(ticket)!=null&&(host.sessions.running(workerSessionId(ticket.id))||settling.containsKey(ticket.id))
    private fun launchFailed(ticketId:String,assignmentId:String,error:Throwable){
        val ticket=host.store.tickets.get(ticketId) ?: return
        if(!liveTicket(ticket)||latestAssignment(ticket)?.id!=assignmentId)return
        failed(ticketId,errorText(error))
    }
    private fun failed(ticketId:String,summary:String){
        host.store.atomic {val updated=host.engine.report(ticketId,WorkerReport("failed",summary));host.relay(host.resultRelay(updated,"failed",summary))}
    }
    fun install(){
        check(subscription==null){"Executor events are already installed"}
        subscription=host.sessions.subscribe(object:NativeSessionListener{
            override fun running(sessionId:String){ticketOfSession(sessionId)?.let {settling[it]?.cancel()}}
            override fun personalInput(sessionId:String,at:String){ticketOfSession(sessionId)?.let {personal[it]=at}}
            override fun inputsRead(sessionId:String,messageIds:List<String>){
                val ticketId=ticketOfSession(sessionId) ?: return
                if(host.closing())return
                background(attemptExecutor {
                    val inputs=host.store.tickets.get(ticketId)?.inputs.orEmpty().filter {it.kind=="trigger"&&it.readAt.isNullOrEmpty()&&host.sessions.promptedId(it.id) in messageIds}.map {it.id}
                    if(inputs.isNotEmpty())host.engine.inputsRead(ticketId,inputs)
                    completedExecutor(Unit)
                })
            }
            override fun idle(sessionId:String,cancelled:Boolean){
                if(cancelled||host.closing())return
                val ticket=ticketOfSession(sessionId)?.let(host.store.tickets::get) ?: return
                val assignment=runningAssignment(ticket) ?: return
                if(liveTicket(ticket))background(attemptExecutor {workerIdle(ticket,assignment,sessionId)})
            }
            override fun error(sessionId:String,failure:Throwable){
                val ticket=ticketOfSession(sessionId)?.let(host.store.tickets::get) ?: return
                val assignment=runningAssignment(ticket) ?: return
                if(!liveTicket(ticket)||host.closing())return
                if(retries(assignment.id,failure))resumeAfter(ticket.id,assignment.id,failure)
                else background(attemptExecutor {failed(ticket.id,errorText(failure));completedExecutor(Unit)})
            }
        })
    }
    fun resume(){
        for(ticket in host.store.tickets.open().sortedBy {it.createdAt}){
            val running=runningAssignment(ticket);val latest=latestAssignment(ticket)
            if(running!=null){
                if(host.sessions.exists(workerSessionId(ticket.id)))host.sessions.cancel(workerSessionId(ticket.id),true)
                stopWork(ticket.id,"dsh-superagent restarted",true)
                host.engine.assignmentInterrupted(ticket.id,running.id)
            } else if(latest?.state=="pending"&&!waitsForPerson(ticket))start(ticket,latest)
        }
    }
    private fun background(work:CompletionStage<Unit>):CompletionStage<Unit> = work.whenCompleteAsync({_,failure->
        if(failure==null){if(host.health.get()?.state=="error")host.health.set(Health("ready","Worker events are handled",now()))}
        else host.health.set(Health("error",errorText(unwrapExecutorFailure(failure)),now()))
    },host.control)
    private fun retries(id:String,error:Throwable):Boolean {
        val tries=transient[id]?:0
        if(!transientFailure(error)||tries>=3){transient.remove(id);return false}
        transient[id]=tries+1;return true
    }
    private fun resumeAfter(ticketId:String,assignmentId:String,error:Throwable){
        val tries=transient.getValue(assignmentId)
        val text="Your last turn failed for a passing reason (${errorText(error).take(200)}). Continue the assignment where it stopped."
        resuming.add(assignmentId)
        fun go(){
            if(host.closing())return
            val ticket=host.store.tickets.get(ticketId)
            if(ticket==null||!liveTicket(ticket)||runningAssignment(ticket)?.id!=assignmentId){resuming.remove(assignmentId);return}
            if(host.paused()){after(timing.slotWaitMs,::go);return}
            val waking=!running(ticket)
            try{if(waking)slots.reserve(ticketId,StartKind.wake)}catch(failure:Later){after(timing.slotWaitMs,::go);return}
            val sent=attemptExecutor {host.sessions.prompt(workerSessionId(ticketId),"retry:$assignmentId:$tries",text,DeliveryMode.Queue)}
                .whenCompleteAsync({_,_->if(waking)slots.free(ticketId);resuming.remove(assignmentId)},host.control)
            background(sent).whenCompleteAsync({_,failure->if(failure!=null)failed(ticketId,errorText(unwrapExecutorFailure(failure)))},host.control)
        }
        after(timing.transientBackoffMs*(1L shl (tries-1)),::go)
    }
    private fun after(ms:Long,then:()->Unit){
        lateinit var timer:ScheduledFuture<*>
        timer=host.control.schedule({timers.remove(timer);if(!disposed)then()},ms,TimeUnit.MILLISECONDS)
        timers.add(timer)
    }
    private fun handOff(ticketId:String,sessionId:String){
        track(ticketId,attemptExecutor {host.background.stopSubagents(sessionId,true)})
        val record=left.getOrPut(ticketId){Left()}
        for(job in host.background.runningJobs(sessionId,record.jobs)){
            record.jobs.add(job.id)
            background(host.background.collectJob(sessionId,job,record.collect).thenComposeAsync({ended->
                if(ended==null)completedExecutor(Unit) else host.sessions.prompt(sessionId,"ended:${job.id}","Your background job ${ended.name} ended: ${ended.status}.",DeliveryMode.Inject("Background job ended"))
            },host.control))
        }
    }
    private fun workerIdle(ticket:Ticket,idle:Assignment,sessionId:String):CompletionStage<Unit> = host.sessions.whenIdle(sessionId).thenComposeAsync({
        if(resuming.contains(idle.id)||host.sessions.running(sessionId))return@thenComposeAsync completedExecutor(Unit)
        transient.remove(idle.id)
        fun live():Ticket?=host.store.tickets.get(ticket.id)?.takeIf {liveTicket(it)&&runningAssignment(it)?.id==idle.id}
        val before=live() ?: return@thenComposeAsync completedExecutor(Unit)
        if(host.closing())return@thenComposeAsync completedExecutor(Unit)
        val report=runningAssignment(before)?.report;val person=personal[ticket.id]
        if(handedOff(before)&&!(report!=null&&person!=null&&person>report.at)){
            host.engine.turnEnded(ticket.id,idle.id);handOff(ticket.id,sessionId);return@thenComposeAsync completedExecutor(Unit)
        }
        settling[ticket.id]?.cancel()
        val look=CancelSignal();val linked=CancelSignal()
        val hooks=listOf(host.lifetime.onCancel(linked::cancel),look.onCancel(linked::cancel))
        settling[ticket.id]=look
        val except=left[ticket.id]?.jobs.orEmpty()
        host.background.untilQuiet(sessionId,linked,except).whenCompleteAsync({_,_->
            hooks.forEach {it.close()};if(settling[ticket.id]===look)settling.remove(ticket.id)
        },host.control).thenApplyAsync({quiet->
            val current=live()
            if(host.closing()||look.isCancelled||!quiet||current==null||resuming.contains(idle.id))return@thenApplyAsync Unit
            host.engine.turnEnded(ticket.id,idle.id)
            if(handedOff(current))return@thenApplyAsync Unit
            host.sessions.wholeTaskTurn(sessionId)?.let {turn->wholeTaskEnded(current,turn);return@thenApplyAsync Unit}
            val text=host.sessions.lastAssistantText(sessionId).trim()
            host.store.atomic {
                val previous=latestReport(current)?.summary.orEmpty()
                val updated=host.engine.report(ticket.id,WorkerReport("waiting",text.ifEmpty {previous}))
                if(text.isNotEmpty())host.relay(host.resultRelay(updated,"waiting",text))
                else if(previous.isBlank())host.relay(host.resultRelay(updated,"waiting","Worker ended without a status report. Use orchestrator_ticket_request_status to request one."))
            };Unit
        },host.control)
    },host.control)
    /**
     * A worker whose model runs the whole task cannot call the report tool. Its completed turn is
     * reported for it as ready, so the ticket ends and its final message reaches the main session;
     * a turn that ended without a result is reported as failed with the reason. A failed turn was
     * already reported by the error path and is left as it is.
     */
    private fun wholeTaskEnded(ticket:Ticket,turn:WholeTaskTurn){
        if(turn.completed){
            host.store.atomic {
                val updated=host.engine.report(ticket.id,WorkerReport("ready",turn.text))
                host.relay(host.resultRelay(updated,"ready",turn.text))
            };return
        }
        if(latestReport(ticket)?.state=="failed")return
        failed(ticket.id,WHOLE_TASK_NO_RESULT)
    }
    private fun handedOff(ticket:Ticket):Boolean {
        val assignment=runningAssignment(ticket);val report=assignment?.report
        val since=!assignment?.deliveredAt.isNullOrEmpty()&&report!=null&&assignment!!.deliveredAt!!>=report.at
        return ((report?.state=="ready"||ticket.attention!=null)&&!since)||waitsForPerson(ticket)
    }
    private fun fromPerson(input:TicketInput?):Boolean=if(input?.kind=="trigger")input.human==true&&input.context!=true else input?.kind=="text"
    private fun now()=instantTime(Instant.now())
    private fun errorText(error:Throwable)="Error: "+(error.message?:error.javaClass.simpleName)
    override fun close(){
        disposed=true;subscription?.close();subscription=null;timers.forEach {it.cancel(false)};timers.clear()
    }
}
