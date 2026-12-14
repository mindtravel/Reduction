package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.resultRelay
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.Assessor
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineOptions
import com.mindtravel.reduction.plugin.harness.superagent.core.GateResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketInput
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.EndedWorkerJob
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ExecutorTiming
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NamedWorkerJob
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.PrepareFailed
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerChildren
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerJob
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerJobs
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerRelay
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceCommands
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceExecutor
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceExecutorHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.inputMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.mandateInstructions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketExecution
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.transientFailure
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.ExecutorConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SuperAgentExecutorTest {
    /** Pinned runtime-concurrency.spec.ts: status takes precedence over error prose. */
    @Test fun realModelTransportExceptionsUseStatusAndTimeoutCauseBeforeMessageText() {
        val cases = linkedMapOf<String, Pair<Throwable, Boolean>>(
            "503 ordinary body" to (com.mindtravel.reduction.runtime.api.HttpStatusException(503, "Service unavailable") to true),
            "429 ordinary body" to (com.mindtravel.reduction.runtime.api.HttpStatusException(429, "Retry later") to true),
            "401 misleading rate limit body" to (com.mindtravel.reduction.runtime.api.HttpStatusException(401, "rate limit") to false),
            "400 misleading timeout body" to (com.mindtravel.reduction.runtime.api.HttpStatusException(400, "network error") to false),
            "localized timeout cause" to (com.mindtravel.reduction.runtime.api.NetworkException("请求超时", java.net.SocketTimeoutException()) to true),
            "incomplete worker model stream" to (ModelFailure(ModelFailureKind.INCOMPLETE, "模型响应未完整结束") to true),
            "wrapped incomplete worker model stream" to (IllegalStateException("模型请求失败", ModelFailure(ModelFailureKind.INCOMPLETE, "模型响应未完整结束")) to true),
            "truncated invalid output is not a transport failure" to (ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型输出不合法") to false),
        )
        val observed = cases.mapValues { (_, value) -> transientFailure(value.first) }
        assertEquals("Production exception types must follow the pinned transport retry contract",
            cases.mapValues { it.value.second }, observed)
    }
    @get:Rule val folder=TemporaryFolder()
    private fun fixture(name:String="one",max:Int=3)=Fixture(File(folder.root,name),max)
    private fun <T> wait(stage:CompletionStage<T>):T=stage.toCompletableFuture().get(6,TimeUnit.SECONDS)
    private fun observation(h:Fixture,id:String,event:String,state:String):JSONObject = JSONObject().put("event",event).put("state",state).put("proof",
        JSONObject().put("ticket",h.ticket(id).toJson()).put("prompts",JSONArray(h.sessions.prompts.map {JSONObject().put("request",it.requestId).put("session",it.session)}))
            .put("preparations",h.directories.preparations).put("sessionRunning",h.sessions.running(workerSessionId(id)))
            .put("backgroundStops",JSONArray(h.background.stopped)).put("childrenStops",h.background.childrenStops))
    private fun trace(name:String,rows:List<JSONObject>){System.getProperty("superagentExecutorEvidence")?.let{File(it).mkdirs();File(it,"$name.json").writeText(JSONObject().put("scenario",name).put("trace",JSONArray(rows)).toString(2))}}

    @Test fun launchUsesPreparedWorkspaceOriginalBatchAndDurableAssignmentAcknowledgement() = fixture().use {h->
        val id=h.accept("one",title="Analyze original")
        h.idle()
        val ticket=h.ticket(id);assertEquals("running",ticket.assignments.single().state)
        assertTrue(File(ticket.execution!!.directory).isDirectory)
        val prompt=h.sessions.prompts.single();val value=JSONObject(prompt.text)
        assertEquals("assignment:$id",prompt.requestId);assertEquals("one",value.getJSONObject("trigger").getString("trigger_id"))
        assertEquals("request one",value.getJSONObject("trigger").getString("text"))
        assertFalse(value.has("assignment"));assertEquals(ticket.title,h.sessions.info.getValue(workerSessionId(id)).title)
    }
    @Test fun replacementWaitsForOldBackgroundStopAndDoesNotRepeatTheFirstAssignment() = fixture().use {h->
        val id=h.accept();h.idle();val old=h.ticket(id).assignments.single().id
        val stop=h.hold<Unit>();h.background.stop={_,_,_->stop}
        h.control {h.engine.report(id,WorkerReport("failed","retry requested"));h.engine.retryTicket(id)}
        h.barrier();assertEquals(1,h.sessions.prompts.size);assertEquals("pending",h.ticket(id).assignments.last().state)
        assertTrue(h.sessions.cancelled.contains(workerSessionId(id) to false))
        stop.complete(Unit);h.idle()
        val second=JSONObject(h.sessions.prompts.last().text)
        assertEquals(2,second.getInt("assignment"));assertFalse(second.has("trigger"));assertTrue(second.getString("note").contains("person retried"))
        assertEquals(listOf("ended","running"),h.ticket(id).assignments.map {it.state});assertNotEquals(old,h.ticket(id).assignments.last().id)
    }
    @Test fun staleLaunchAfterAnAsyncSourceReadCannotWakeAnEndedTicket() = fixture().use {h->
        val link=h.hold<Map<String,String>>();val entered=CountDownLatch(1)
        h.link={entered.countDown();link}
        val id=h.accept();assertTrue(entered.await(3,TimeUnit.SECONDS))
        val rows=mutableListOf(observation(h,id,"XE01","Preparing"))
        h.control {h.engine.stopTicket(id)};link.complete(emptyMap());h.idle()
        assertTrue(h.sessions.prompts.isEmpty());assertEquals("stopped",h.ticket(id).ended!!.outcome)
        rows+=observation(h,id,"XE03","Obsolete");trace("launch-obsolete",rows)
    }
    @Test fun deliverySeparatesAcknowledgementFromActualReadAndDropsAStaleAsyncCallback() = fixture().use {h->
        val id=h.accept();h.idle();h.tick()
        h.control {h.engine.receive(h.trigger("follow"))};h.idle()
        val input=h.ticket(id).inputs.single();assertEquals("trigger",input.kind);assertNull(input.readAt);assertTrue(input.readRecorded)
        assertTrue(h.ticket(id).undelivered.isEmpty())
        h.control {h.sessions.read(workerSessionId(id),listOf(h.sessions.promptedId(input.id)))}
        assertNotNull(h.ticket(id).inputs.single().readAt)
        val link=h.hold<Map<String,String>>();val entered=CountDownLatch(1);h.link={entered.countDown();link}
        h.tick();h.control {h.engine.receive(h.trigger("late"))};assertTrue(entered.await(3,TimeUnit.SECONDS))
        val before=h.sessions.prompts.size;h.control {h.engine.stopTicket(id)}
        link.complete(emptyMap());h.idle();assertEquals(before,h.sessions.prompts.size);assertNull(h.ticket(id).delivery)
    }
    @Test fun prepareFailureIsNotAutomaticallyRetriedButTransientLaunchFailureIsBounded() = fixture().use {h->
        h.directories.failure=PrepareFailed("The prepare command failed: invalid command")
        val failed=h.accept("bad","bad");h.idle()
        assertEquals("failed",h.ticket(failed).assignments.single().report!!.state);assertFalse(h.effects.pending(EffectKind.launch))
        assertEquals(1,h.directories.preparations);assertEquals(1,h.relays.size)
        h.directories.failure=IllegalStateException("network error")
        val temporary=h.accept("network","network");h.idle()
        assertNull(h.ticket(temporary).assignments.single().report)
        repeat(3){h.clock.addAndGet(40000);h.idle()}
        assertEquals("failed",h.ticket(temporary).assignments.single().report!!.state)
        assertFalse(h.effects.pending(EffectKind.launch));assertEquals(5,h.directories.preparations)
    }
    @Test fun shutdownDoesNotTurnAPassingLaunchFailureIntoATicketFailure() = fixture().use {h->
        val prepared=h.hold<Unit>();val entered=CountDownLatch(1);h.directories.prepareHook={entered.countDown();prepared}
        val id=h.accept();assertTrue(entered.await(3,TimeUnit.SECONDS));h.closing=true
        prepared.completeExceptionally(IllegalStateException("aborted"));h.idle()
        assertEquals("pending",h.ticket(id).assignments.single().state);assertNull(h.ticket(id).assignments.single().report)
        assertTrue(h.effects.pending(EffectKind.launch))
    }
    @Test fun launchesRespectSlotsAndAHumanFollowupCanUseTheExtraSlot() = fixture(max=1).use {h->
        val one=h.accept("one","one");h.idle();val two=h.accept("two","two");h.idle()
        assertEquals("pending",h.ticket(two).assignments.single().state);assertEquals(1,h.executor.activeCount())
        h.control {h.sessions.running.remove(workerSessionId(one))};h.idle()
        assertEquals("running",h.ticket(two).assignments.single().state)
        h.tick();h.control {h.engine.receive(h.trigger("person","one"))};h.idle()
        assertTrue(h.sessions.running(workerSessionId(one)));assertTrue(h.sessions.running(workerSessionId(two)))
        assertEquals(2,h.executor.activeCount())
    }
    @Test fun readyOwnTurnStopsBackgroundAfterCommitWithoutCancellingItsFinalReply() = fixture().use {h->
        val id=h.accept();h.idle();val session=workerSessionId(id)
        h.control {h.engine.report(id,WorkerReport("ready","done"))};h.idle()
        assertFalse(h.sessions.cancelled.any {it.first==session});assertEquals(listOf(session),h.background.stopped)
        assertEquals("completed",h.ticket(id).ended!!.outcome)
    }
    @Test fun rolledBackHumanStopDoesNotCancelSessionOrBackgroundWork() = fixture().use {h->
        val id=h.accept();h.idle()
        assertThrows(ExecutionException::class.java){h.control {h.store.atomic {h.engine.stopTicket(id);error("rollback")}}}
        assertTrue(h.sessions.cancelled.isEmpty());assertTrue(h.background.stopped.isEmpty());assertNull(h.ticket(id).ended)
    }
    @Test fun workerIdleWaitsForRealBackgroundQuietThenReportsWaiting() = fixture().use {h->
        val id=h.accept();h.idle();val quiet=h.hold<Boolean>();h.background.quiet={_,_,_->quiet}
        h.control {h.sessions.last[workerSessionId(id)]="Finished this turn";h.sessions.idle(workerSessionId(id))};h.barrier()
        assertNull(h.ticket(id).assignments.single().idleAt);assertEquals(1,h.executor.activeCount())
        val rows=mutableListOf(observation(h,id,"XS01","Background"))
        quiet.complete(true);h.barrier();h.idle();h.barrier()
        assertNotNull(h.ticket(id).assignments.single().idleAt);assertEquals("waiting",h.ticket(id).assignments.single().report!!.state)
        assertEquals("Finished this turn",h.ticket(id).assignments.single().report!!.summary);assertEquals(1,h.relays.size)
        rows+=observation(h,id,"XS04","Idle");trace("quiet",rows)
    }
    @Test fun handoffStopsChildrenButLeavesAndCollectsTheUsersBackgroundJob() = fixture().use {h->
        val id=h.accept();h.idle();val ended=h.hold<EndedWorkerJob?>();h.background.jobs=listOf(NamedWorkerJob("server","server (preview)"));h.background.collect={_,_,_->ended}
        val rows=mutableListOf<JSONObject>()
        h.control {h.engine.report(id,WorkerReport("blocked","Choose next action"));h.sessions.idle(workerSessionId(id));rows+=observation(h,id,"XS01","Background")};h.barrier()
        assertEquals(1,h.background.childrenStops);assertTrue(h.background.killed.isEmpty());assertEquals(0,h.executor.activeCount())
        rows+=observation(h,id,"XS05","Idle");trace("handoff",rows)
        ended.complete(EndedWorkerJob("server (preview)","done"));h.barrier();h.idle()
        val injected=h.sessions.prompts.last();assertTrue(injected.mode is DeliveryMode.Inject);assertEquals("ended:server",injected.requestId)
        assertFalse(h.sessions.running(workerSessionId(id)))
    }
    @Test fun transientWorkerErrorRetriesWithoutEndingItsTurnAndCancelledIdleIsIgnored() = fixture().use {h->
        val id=h.accept();h.idle();val session=workerSessionId(id)
        h.control {h.sessions.error(session,IllegalStateException("HTTP 429 rate limit"));h.sessions.idle(session)}
        assertNull(h.ticket(id).assignments.single().idleAt)
        h.sessions.waitForRequest {it.startsWith("retry:")}
        assertNull(h.ticket(id).assignments.single().report)
        h.control {h.sessions.idle(session,true)};h.barrier();assertNull(h.ticket(id).assignments.single().idleAt)
    }
    /** runtime-concurrency.spec.ts:475. Advance the timer scheduled by the actual executor defaults. */
    @Test fun defaultBackgroundLimitKillsJobsAtThirtyMinutesAndLeavesChildrenRunning() {
        val timers = LongTimers()
        Fixture(File(folder.root, "default-background-limit"), loop = timers, timing = ExecutorTiming()).use { h ->
            val ticket = h.accept()
            h.idle()
            val session = workerSessionId(ticket)
            val job = WorkerJob("job", session, "running", "pnpm test\n  --watch=false")
            val jobEnd = h.hold<String>()
            val childEnd = h.hold<Boolean>()
            val killed = mutableListOf<String>()
            val jobs = object : WorkerJobs {
                override fun list(caller: String) = if (jobEnd.isDone) emptyList() else listOf(job)
                override fun wait(id: String, timeoutMs: Long, caller: String, signal: CancelSignal?) = jobEnd
                override fun kill(id: String, caller: String, reason: String) {
                    assertEquals(session, caller)
                    killed += id
                    jobEnd.complete("killed")
                }
                override fun subscribe(owner: String, listener: (String) -> Unit) = AutoCloseable {}
            }
            val children = object : WorkerChildren {
                override fun waitForChildren(parentSessionId: String) = childEnd
                override fun liveChildren(parentSessionId: String) = CompletableFuture.completedFuture(listOf("child"))
                override fun drainChildren(parentSessionId: String, childIds: List<String>): CompletionStage<Unit> {
                    error("The idle limit must not drain a child")
                }
            }
            h.background.delegate = NativeWorkerBackground(h.sessions, jobs, children, h.loop)
            h.control {
                h.sessions.last[session] = "The tests run in the background."
                h.sessions.idle(session)
            }
            h.barrier()
            h.control { timers.advance(29) }
            h.barrier()
            assertTrue(killed.isEmpty())
            assertNull(h.ticket(ticket).assignments.single().report)
            assertEquals(1, h.executor.activeCount())
            h.control { timers.advance(1) }
            h.barrier()
            assertEquals(listOf("job"), killed)
            assertFalse(childEnd.isDone)
            assertEquals(0, h.background.childrenStops)
            val report = h.ticket(ticket).assignments.single().report!!
            assertEquals("waiting", report.state)
            assertEquals("The tests run in the background.\n\nBackground jobs ran 30 minutes after the worker's turn ended and were killed: job (pnpm test).", report.summary)
            val notice = h.sessions.prompts.last()
            assertTrue(notice.mode is DeliveryMode.Inject)
            assertEquals("Your background jobs ran 30 minutes after your turn ended and were killed: job (pnpm test).", notice.text)
            assertEquals(report.summary, h.relays.last().text)
        }
    }
    @Test fun hostRestartRequeuesInterruptedAssignmentAfterStoppingItsPreviousResources() {
        val root=File(folder.root,"restart");var id="";var old=""
        Fixture(root).use {h->id=h.accept();h.idle();old=h.ticket(id).assignments.single().id}
        Fixture(root,autoStart=false).use {h->
            val barrier=h.hold<Unit>();h.background.stop={_,_,_->barrier}
            h.control {h.executor.resume();h.effects.start()};h.barrier()
            assertEquals(listOf("ended","pending"),h.ticket(id).assignments.map {it.state});assertTrue(h.sessions.prompts.isEmpty())
            barrier.complete(Unit);h.idle()
            assertEquals("running",h.ticket(id).assignments.last().state);assertNotEquals(old,h.ticket(id).assignments.last().id)
            assertTrue(h.ticket(id).inputs.last().text!!.contains("Do not repeat an already completed external operation"))
        }
    }
    @Test fun physicalJobExitIsCollectedBeforeReplacementStarts() = fixture().use {h->
        val id=h.accept();h.idle();val session=workerSessionId(id)
        val java=File(System.getProperty("java.home"),"bin/java.exe").takeIf(File::exists) ?: File(System.getProperty("java.home"),"bin/java")
        val process=ProcessBuilder(java.path,"-cp",System.getProperty("java.class.path"),ExecutorStopProbe::class.java.name).redirectErrorStream(true).start()
        val io=Executors.newSingleThreadExecutor();val stopped=h.hold<String>();val killed=CountDownLatch(1)
        try {
            assertEquals("READY",io.submit<String>{process.inputStream.bufferedReader().readLine()}.get(4,TimeUnit.SECONDS))
            assertTrue(process.isAlive)
            val jobs=object:WorkerJobs{
                override fun list(caller:String)=if(process.isAlive)listOf(WorkerJob("job",session,"running","fixture"))else emptyList()
                override fun wait(id:String,timeoutMs:Long,caller:String,signal:CancelSignal?)=stopped
                override fun kill(id:String,caller:String,reason:String){process.destroy();killed.countDown()}
                override fun subscribe(owner:String,listener:(String)->Unit)=AutoCloseable{}
            }
            h.background.delegate=NativeWorkerBackground(h.sessions,jobs,null,h.loop)
            h.control {h.engine.report(id,WorkerReport("failed","retry"));h.engine.retryTicket(id)}
            assertTrue(killed.await(3,TimeUnit.SECONDS));assertTrue(process.waitFor(3,TimeUnit.SECONDS));assertFalse(process.isAlive)
            h.barrier();assertEquals(1,h.sessions.prompts.size)
            stopped.complete("exited");h.idle();assertEquals(2,h.sessions.prompts.size)
        } finally {stopped.complete("exited");process.destroyForcibly();process.waitFor(3,TimeUnit.SECONDS);io.shutdownNow();io.awaitTermination(3,TimeUnit.SECONDS)}
    }
    @Test fun formatterAndExecutionFollowUpstreamBoundedContextAndPolicyText() = fixture().use {h->
        val trigger=h.trigger("long").copy(text="段落".repeat(400));val card=triggerMessage(trigger,mapOf("source_url" to "https://example.test"),"read log",h.trigger("parent"))
        assertEquals(601,card.getString("text").length);assertEquals(800,card.getInt("chars"));assertEquals("trigger/long",card.getString("read"))
        assertEquals("parent",card.getJSONObject("replies_to").getString("trigger_id"))
        assertNull(inputMessage(TicketInput("old","reopen","")))
        val changed=inputMessage(TicketInput("policy","policy-changed","",effect=mapOf("requesterAllowed" to false,"requester" to mapOf("id" to "robot","source" to "chat"))))!!
        assertTrue(changed.contains("robot on chat"));assertFalse(changed.contains("person"))
        assertTrue(transientFailure(IllegalStateException("HTTP 503")));assertFalse(transientFailure(IllegalStateException("invalid directory")))
        val id=h.accept();h.idle();val ticket=h.ticket(id).copy(mandate=h.ticket(id).mandate.copy(strength="inferred",basis=mapOf("rules" to listOf("copy"))))
        val execution=ticketExecution(ticket,Outcome.Accept("Fix","typo",AssessmentReason.Words("ask"),name="fix-typo"),SuperAgentSettings(),h.root.path)
        assertTrue(execution.assignment.contains("Proactively accepted under copy. Scope: typo."));assertTrue(mandateInstructions(ticket.mandate).contains("limited proactive"))
    }
    @Test fun cancelledSynchronousToolReturnIsPartOfTheReplacementBarrierEvenWithoutJobs() = fixture().use {h->
        val id=h.accept();h.idle();val unwinding=h.hold<Unit>()
        h.sessions.idleWait=unwinding
        h.control {h.engine.report(id,WorkerReport("failed","retry"));h.engine.retryTicket(id)};h.barrier()
        assertEquals(1,h.sessions.prompts.size);assertEquals("pending",h.ticket(id).assignments.last().state)
        unwinding.complete(Unit);h.idle()
        assertEquals(2,h.sessions.prompts.size);assertEquals("running",h.ticket(id).assignments.last().state)
    }
    @Test fun documentedLaunchRetryDeliveryAndStopEdgesHaveNativeEvidence() = fixture().use {h->
        val gate=h.hold<Unit>();val entered=CountDownLatch(1)
        h.directories.prepareHook={entered.countDown();gate}
        val id=h.accept();assertTrue(entered.await(3,TimeUnit.SECONDS))
        val rows=mutableListOf(observation(h,id,"XE01","Preparing"))
        gate.completeExceptionally(IllegalStateException("network error"));h.idle()
        assertTrue(h.effects.pending(EffectKind.launch));assertNull(h.ticket(id).assignments.single().report)
        rows+=observation(h,id,"XE05","Deferred")
        val retried=h.hold<Unit>();val retryEntered=CountDownLatch(1);h.directories.prepareHook={retryEntered.countDown();retried}
        h.clock.addAndGet(5000);h.effects.kick();assertTrue(retryEntered.await(3,TimeUnit.SECONDS))
        rows+=observation(h,id,"XE06","Preparing")
        File(h.ticket(id).execution!!.directory).mkdirs();retried.complete(Unit);h.idle()
        assertEquals("running",h.ticket(id).assignments.single().state);rows+=observation(h,id,"XE02","Running")
        h.tick();h.control {h.engine.receive(h.trigger("follow-up"))};h.idle()
        assertTrue(h.ticket(id).undelivered.isEmpty());rows+=observation(h,id,"XE07","Running")
        val stop=h.hold<Unit>();h.background.stop={_,_,_->stop}
        val old=h.ticket(id).assignments.single().id
        h.control {h.engine.stopTicket(id)};h.barrier()
        val stopRows=mutableListOf(observation(h,id,"XS02","Stopping"))
        assertFalse(stop.isDone);assertEquals("stopped",h.ticket(id).ended!!.outcome)
        h.control {h.engine.assignmentStarted(id,old)}
        assertEquals("ended",h.ticket(id).assignments.single().state);rows+=observation(h,id,"XE08","Obsolete")
        trace("launch-retry-delivery",rows)
        stop.complete(Unit);h.barrier();h.idle()
        stopRows+=observation(h,id,"XS06","Idle");trace("stop",stopRows)
    }
    @Test fun documentedFailedPreparationDoesNotStartTheSession() = fixture().use {h->
        val prepare=h.hold<Unit>();val entered=CountDownLatch(1);h.directories.prepareHook={entered.countDown();prepare}
        val id=h.accept();assertTrue(entered.await(3,TimeUnit.SECONDS))
        val rows=mutableListOf(observation(h,id,"XE01","Preparing"))
        prepare.completeExceptionally(PrepareFailed("The prepare command failed"));h.idle()
        assertEquals("failed",h.ticket(id).assignments.single().report!!.state);assertTrue(h.sessions.prompts.isEmpty())
        rows+=observation(h,id,"XE04","Failed");trace("prepare-failed",rows)
    }
    @Test fun newTurnAbortsTheOldBackgroundLookWithoutAWaitingReport() = fixture().use {h->
        val id=h.accept();h.idle();val looked=CountDownLatch(1)
        h.background.quiet={_,signal,_->h.hold<Boolean>().also {pending->signal.onCancel {pending.complete(false)};looked.countDown()}}
        h.control {h.sessions.idle(workerSessionId(id))};assertTrue(looked.await(3,TimeUnit.SECONDS))
        val rows=mutableListOf(observation(h,id,"XS01","Background"))
        h.tick();h.control {h.engine.receive(h.trigger("wake"))};h.idle()
        assertTrue(h.sessions.running(workerSessionId(id)));assertNull(h.ticket(id).assignments.single().report)
        rows+=observation(h,id,"XS03","Working");trace("new-turn",rows)
    }
    @Test fun nativeDirectoryPreparationRunsOnceCreatesAndVerifiesTheActualDirectory() {
        val root=File(folder.root,"native-prepare");val path=File(root,"ticket")
        val control=Executors.newSingleThreadScheduledExecutor();val io=Executors.newSingleThreadExecutor()
        val calls=CopyOnWriteArrayList<String>()
        val commands=object:WorkspaceCommands{
            override fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit>{
                assertEquals(root.absolutePath,directory);assertEquals("t",environment["TICKET"]);assertTrue(File(directory).isDirectory);calls.add(command);return CompletableFuture.completedFuture(Unit)
            }
            override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit>{assertTrue(File(directory).isDirectory);calls.add("verified");return CompletableFuture.completedFuture(Unit)}
        }
        try {
            val dirs=NativeWorkspaceDirectories(commands,io,control)
            assertFalse(wait(dirs.exists(path.path)))
            wait(dirs.prepare(path.path," prepare ",mapOf("TICKET" to "t"),CancelSignal(),1000))
            assertTrue(wait(dirs.exists(path.path)));assertEquals(listOf("prepare","verified"),calls.toList())
        } finally {io.shutdown();control.shutdown();assertTrue(io.awaitTermination(3,TimeUnit.SECONDS));assertTrue(control.awaitTermination(3,TimeUnit.SECONDS))}
    }
    @Test fun failedPreparationRemovesOnlyAnEmptyDirectoryAndKeepsPartialArtifacts() {
        for(nonempty in listOf(false,true)){
            val path=File(folder.root,"failed-$nonempty/ticket");val control=Executors.newSingleThreadScheduledExecutor();val io=Executors.newSingleThreadExecutor()
            val commands=object:WorkspaceCommands{
                override fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit>{path.mkdirs();if(nonempty)File(path,"partial").writeText("preserve");throw IllegalStateException("bad prepare")}
                override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit> = error("Failed preparation cannot be verified")
            }
            try {
                val error=assertThrows(ExecutionException::class.java){wait(NativeWorkspaceDirectories(commands,io,control).prepare(path.path,"prepare",emptyMap(),CancelSignal(),1000))}
                assertTrue(error.cause is PrepareFailed);assertEquals(nonempty,path.exists());if(nonempty)assertEquals("preserve",File(path,"partial").readText())
            }finally{io.shutdown();control.shutdown();assertTrue(io.awaitTermination(3,TimeUnit.SECONDS));assertTrue(control.awaitTermination(3,TimeUnit.SECONDS))}
        }
    }
    @Test fun preparationTimeoutCancelsTheActualCommandAndStillWaitsForItsExit() {
        val control=Executors.newSingleThreadScheduledExecutor();val io=Executors.newSingleThreadExecutor();val cancelled=CountDownLatch(1);val command=CompletableFuture<Unit>()
        val commands=object:WorkspaceCommands{
            override fun run(text:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit>{signal.onCancel(cancelled::countDown);return command}
            override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit> = error("Cancelled preparation cannot pass verification")
        }
        try{
            val stage=NativeWorkspaceDirectories(commands,io,control).prepare(File(folder.root,"timeout/ticket").path,"prepare",emptyMap(),CancelSignal(),30)
            assertTrue(cancelled.await(3,TimeUnit.SECONDS));assertFalse(stage.toCompletableFuture().isDone)
            command.completeExceptionally(CancellationException("actual command exited"))
            assertTrue(assertThrows(ExecutionException::class.java){wait(stage)}.cause is PrepareFailed)
        }finally{command.completeExceptionally(CancellationException());io.shutdownNow();control.shutdownNow();io.awaitTermination(3,TimeUnit.SECONDS);control.awaitTermination(3,TimeUnit.SECONDS)}
    }
    @Test fun failedJobKillDoesNotSkipSubagentDrainAndSubagentCompletionIsCancelledAndAwaited() {
        val loop=Executors.newSingleThreadScheduledExecutor();val sessions=Sessions();val id="worker-x";val events=CopyOnWriteArrayList<String>()
        sessions.info[id]=SessionInfo(id,folder.root.path,"x",SessionRole.worker);sessions.running.add(id)
        val child=CompletableFuture<Unit>();val stopped=CompletableFuture<Unit>();sessions.idleWait=stopped;val draining=CountDownLatch(1)
        val children=object:WorkerChildren{
            override fun waitForChildren(parentSessionId:String)=CompletableFuture.completedFuture(false)
            override fun liveChildren(parentSessionId:String)=CompletableFuture.completedFuture(listOf("child"))
            override fun drainChildren(parentSessionId:String,childIds:List<String>):CompletionStage<Unit>{events.add("drain");draining.countDown();return child}
        }
        val jobs=object:WorkerJobs{
            override fun list(caller:String)=listOf(WorkerJob("job",id,"running"))
            override fun wait(job:String,timeoutMs:Long,caller:String,signal:CancelSignal?)=CompletableFuture.completedFuture("stopped")
            override fun kill(job:String,caller:String,reason:String){events.add("kill");error("kill failed")}
            override fun subscribe(owner:String,listener:(String)->Unit)=AutoCloseable{}
        }
        try{
            val background=NativeWorkerBackground(sessions,jobs,children,loop)
            val work=loop.submit<CompletionStage<Unit>>{background.stopBackground(id,"stop",true)}.get()
            assertTrue(draining.await(3,TimeUnit.SECONDS))
            assertEquals(listOf("kill","drain"),events.toList());assertFalse(work.toCompletableFuture().isDone)
            child.complete(Unit);loop.submit {}.get();loop.submit {}.get()
            assertTrue(sessions.cancelled.contains(id to true));assertFalse(work.toCompletableFuture().isDone)
            stopped.complete(Unit);assertThrows(ExecutionException::class.java){wait(work)}
        }finally{child.complete(Unit);stopped.complete(Unit);loop.shutdown();assertTrue(loop.awaitTermination(3,TimeUnit.SECONDS))}
    }
    @Test fun shutdownObservationTimeoutDoesNotCompleteTheNativeResourceBarrier() = Fixture(File(folder.root,"shutdown"),shutdownTimeout=30).use {h->
        h.accept();h.idle();val stop=h.hold<Unit>();h.background.stop={_,_,_->stop};h.closing=true
        assertThrows(ExecutionException::class.java){h.control {h.executor.shutdownQuiescence()}}
        val observed=h.control {h.executor.shutdown()}
        val actual=h.control {h.executor.shutdownQuiescence()}
        wait(observed);assertFalse(actual.toCompletableFuture().isDone);assertFalse(stop.isDone)
        stop.complete(Unit);wait(actual)
        assertFalse(h.sessions.running("worker-"+h.store.tickets.list().single().id))
    }
    @Test fun nativeResourceBarrierDoesNotHideAStopFailure() = Fixture(File(folder.root,"shutdown-failure"),shutdownTimeout=30).use {h->
        h.accept();h.idle();h.background.stop={_,_,_->throw IllegalStateException("process exit unconfirmed")};h.closing=true
        wait(h.control {h.executor.shutdown()})
        val error=assertThrows(ExecutionException::class.java){wait(h.control {h.executor.shutdownQuiescence()})}
        assertTrue(error.cause!!.message!!.contains("did not confirm"))
    }

    private class Fixture(val root:File,max:Int=3,autoStart:Boolean=true,shutdownTimeout:Long=10_000,
                          val loop:ScheduledExecutorService=Executors.newSingleThreadScheduledExecutor(),
                          timing:ExecutorTiming=ExecutorTiming(transientBackoffMs=30,slotWaitMs=10,
                              backgroundLimitMs=2000,shutdownStopMs=shutdownTimeout)):AutoCloseable {
        val clock=AtomicLong(Instant.parse("2026-12-01T00:00:00Z").toEpochMilli())
        val store=Store(JdbcSqliteDatabase(File(root,"core.sqlite")))
        val board=HealthBoard();val effects=Effects(store,board,clock::get,loop)
        val sessions=Sessions();val background=Background();val directories=Directories()
        val lifetime=CancelSignal();val relays=CopyOnWriteArrayList<WorkerRelay>()
        var link:(Trigger)->CompletionStage<Map<String,String>> = {CompletableFuture.completedFuture(emptyMap())}
        @Volatile var closing=false
        @Volatile var paused=false
        val holds=CopyOnWriteArrayList<CompletableFuture<*>>()
        lateinit var engine:Engine
        val executor:WorkspaceExecutor
        init {
            store.saveSettings(SuperAgentSettings(executor=ExecutorConfig(maxWorkers=max)))
            val host=object:WorkspaceExecutorHost{
                override val store get()=this@Fixture.store;override val effects get()=this@Fixture.effects;override val engine get()=this@Fixture.engine
                override val sessions get()=this@Fixture.sessions;override val background get()=this@Fixture.background;override val directories get()=this@Fixture.directories
                override val control get()=loop;override val lifetime get()=this@Fixture.lifetime;override val health=board.claim("worker")
                override val stateDirectory=root.absolutePath
                override fun settings()=store.settings();override fun closing()=this@Fixture.closing;override fun paused()=this@Fixture.paused
                override fun environment(ticket:Ticket)=emptyMap<String,String>()
                override fun sourceLink(trigger:Trigger)=link(trigger);override fun repliedTo(trigger:Trigger):Trigger?=null
                override fun resultRelay(ticket:Ticket,state:String,text:String,replyTo:String?)=WorkerRelay("report:${ticket.id}:${ticket.updatedAt}",text)
                override fun relay(value:WorkerRelay){relays.add(value)}
            }
            executor=WorkspaceExecutor(host,timing)
            engine=Engine(EngineOptions(store,policy={object:Policy {
                override val version="v1";override val paused get()=this@Fixture.paused;override val evalTimeoutMs=60000L
                override fun gate(trigger:Trigger,thread:AgentThread,tickets:List<Ticket>)=GateResult(true,"explicit",mapOf("via" to "addressed","addressed" to "direct"))
                override fun revalidate(mandate:Mandate)=true;override fun admitsInferred(rules:List<String>)=true
            }},scope=SourceScope{_,_->ScopeResult(true)},assessor=object:Assessor{override fun request(candidate:Candidate){}},executor=executor,
                outbox=object:com.mindtravel.reduction.plugin.harness.superagent.core.Outbox {override fun send(message:OutboundMessage){};override fun status(id:String):String?=null;override fun withdraw(id:String){}},
                prepareTicket=executor::prepare,now={instantTime(Instant.ofEpochMilli(clock.get()))}))
            control {executor.install();if(autoStart)effects.start()}
        }
        fun <T> hold():CompletableFuture<T> = CompletableFuture<T>().also{holds.add(it)}
        fun trigger(id:String,thread:String="main")=Trigger(id,"chat",listOf(ThreadRef("chat",thread)),ActorRef("chat","user"),true,instantTime(Instant.ofEpochMilli(clock.get())),"request $id",emptyMap(),"direct")
        fun accept(id:String="one",thread:String="main",title:String="Work"):String=control {
            engine.receive(trigger(id,thread));engine.decide(id,Outcome.Accept(title,title,AssessmentReason.Words("Requested"),name="work-ticket")).ticketId!!
        }
        fun ticket(id:String)=store.tickets.get(id)!!
        fun tick(){clock.addAndGet(1000)}
        fun <T> control(action:()->T):T=loop.submit(Callable(action)).get(6,TimeUnit.SECONDS)
        fun barrier(){repeat(5){control {Unit}}}
        fun idle(){effects.idle().get(6,TimeUnit.SECONDS);barrier()}
        override fun close(){closing=true;lifetime.cancel();holds.forEach{it.completeExceptionally(CancellationException("fixture cleanup"))};control{executor.close()};effects.drain().get(6,TimeUnit.SECONDS);effects.close();loop.shutdown();check(loop.awaitTermination(6,TimeUnit.SECONDS));store.close()}
    }
    /** Short scheduling continues normally. The test drives deadlines that would take minutes. */
    private class LongTimers : ScheduledThreadPoolExecutor(1) {
        private data class Deadline(val at: Long, val action: Runnable, val future: ScheduledFuture<*>)
        private var elapsed = 0L
        private val deadlines = mutableListOf<Deadline>()

        init { removeOnCancelPolicy = true }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            val future = super.schedule(command, delay, unit)
            val millis = unit.toMillis(delay)
            if (millis >= TimeUnit.MINUTES.toMillis(20)) deadlines += Deadline(elapsed + millis, command, future)
            return future
        }

        fun advance(minutes: Long) {
            elapsed += TimeUnit.MINUTES.toMillis(minutes)
            val due = deadlines.filter { it.at <= elapsed }.sortedBy { it.at }
            deadlines.removeAll(due.toSet())
            for (deadline in due) if (deadline.future.cancel(false)) deadline.action.run()
        }
    }
    private data class Prompt(val session:String,val requestId:String,val text:String,val mode:DeliveryMode)
    private class Sessions:WorkerSessions {
        val info=ConcurrentHashMap<String,SessionInfo>();val running=ConcurrentHashMap.newKeySet<String>();val last=ConcurrentHashMap<String,String>()
        val prompts=CopyOnWriteArrayList<Prompt>();val cancelled=CopyOnWriteArrayList<Pair<String,Boolean>>();val listeners=CopyOnWriteArrayList<NativeSessionListener>()
        var idleWait:CompletionStage<Unit>?=null
        override fun ensure(info:SessionInfo):CompletionStage<Unit>{this.info[info.id]=info;return CompletableFuture.completedFuture(Unit)}
        override fun prompt(sessionId:String,requestId:String,text:String,mode:DeliveryMode,authorize:()->Unit,accepted:()->Unit):CompletionStage<Unit>{
            authorize();if(prompts.none {it.session==sessionId&&it.requestId==requestId}){prompts.add(Prompt(sessionId,requestId,text,mode));if(mode !is DeliveryMode.Inject){running.add(sessionId);listeners.forEach {it.running(sessionId)}}};accepted();return CompletableFuture.completedFuture(Unit)
        }
        override fun holds(sessionId:String,requestId:String)=CompletableFuture.completedFuture(prompts.any{it.session==sessionId&&it.requestId==requestId})
        override fun promptedId(requestId:String)="dsh-superagent:${key(requestId)}"
        override fun removePending(sessionId:String,messageId:String)=CompletableFuture.completedFuture(Unit)
        override fun exists(sessionId:String)=info.containsKey(sessionId);override fun running(sessionId:String)=running.contains(sessionId)
        override fun cancel(sessionId:String,keepInbox:Boolean){cancelled.add(sessionId to keepInbox);running.remove(sessionId);listeners.forEach {it.idle(sessionId,true)}}
        override fun whenIdle(sessionId:String)=idleWait ?: CompletableFuture.completedFuture(Unit)
        override fun lastAssistantText(sessionId:String)=last[sessionId].orEmpty()
        override fun resume(sessionId:String)=CompletableFuture.completedFuture(Unit)
        override fun subscribe(listener:NativeSessionListener):AutoCloseable{listeners.add(listener);return AutoCloseable{listeners.remove(listener)}}
        fun idle(id:String,cancelled:Boolean=false){running.remove(id);listeners.forEach {it.idle(id,cancelled)}}
        fun error(id:String,failure:Throwable){listeners.forEach {it.error(id,failure)}}
        fun read(id:String,inputs:List<String>){listeners.forEach {it.inputsRead(id,inputs)}}
        fun waitForRequest(predicate:(String)->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(prompts.none{predicate(it.requestId)}&&System.nanoTime()<end)Thread.sleep(5);check(prompts.any{predicate(it.requestId)})}
    }
    private class Directories:WorkspaceDirectories {
        var failure:Throwable?=null;var prepareHook:(()->CompletionStage<Unit>)?=null;var preparations=0
        override fun exists(directory:String)=CompletableFuture.completedFuture(File(directory).exists())
        override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit>{
            preparations++;failure?.let{throw it};prepareHook?.let{return it()};check(File(directory).mkdirs()||File(directory).isDirectory);return CompletableFuture.completedFuture(Unit)
        }
    }
    private class Background:WorkerBackground {
        var delegate:WorkerBackground?=null;val stopped=CopyOnWriteArrayList<String>();val killed=CopyOnWriteArrayList<String>();var childrenStops=0
        var jobs:List<NamedWorkerJob> = emptyList()
        var stop:(String,String,Boolean)->CompletionStage<Unit> = {_,_,_->CompletableFuture.completedFuture(Unit)}
        var quiet:(String,CancelSignal,Set<String>)->CompletionStage<Boolean> = {_,_,_->CompletableFuture.completedFuture(true)}
        var collect:(String,NamedWorkerJob,CancelSignal)->CompletionStage<EndedWorkerJob?> = {_,_,_->CompletableFuture.completedFuture(null)}
        override fun runningJobs(sessionId:String,except:Set<String>)=delegate?.runningJobs(sessionId,except) ?: jobs.filter{it.id !in except}
        override fun untilQuiet(sessionId:String,signal:CancelSignal,except:Set<String>)=delegate?.untilQuiet(sessionId,signal,except) ?: quiet(sessionId,signal,except)
        override fun killJobs(sessionId:String,reason:String,except:Set<String>):CompletionStage<Unit>{killed.add(sessionId);return delegate?.killJobs(sessionId,reason,except) ?: CompletableFuture.completedFuture(Unit)}
        override fun collectJob(sessionId:String,job:NamedWorkerJob,signal:CancelSignal)=delegate?.collectJob(sessionId,job,signal) ?: collect(sessionId,job,signal)
        override fun stopSubagents(sessionId:String,keepInbox:Boolean):CompletionStage<Unit>{childrenStops++;return delegate?.stopSubagents(sessionId,keepInbox) ?: CompletableFuture.completedFuture(Unit)}
        override fun stopBackground(sessionId:String,reason:String,keepInbox:Boolean):CompletionStage<Unit>{stopped.add(sessionId);return delegate?.stopBackground(sessionId,reason,keepInbox) ?: stop(sessionId,reason,keepInbox)}
    }
}
object ExecutorStopProbe { @JvmStatic fun main(args:Array<String>){println("READY");System.out.flush();Thread.sleep(60_000)} }
