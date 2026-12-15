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
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceStateLease
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.reportRelay
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.ReplyRequest
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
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
import java.net.URLClassLoader
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

private fun WorkspaceRuntime.submitAssistant(reference:AssistantMessageRef,brief:String,host:AssistantIngressHost)=
    receiveFromSource { receive -> AssistantIngress(config.workspace,host,receive).submit(reference,brief) }

class SuperAgentWorkspaceRuntimeTest {
    @get:Rule val folder=TemporaryFolder()
    @Test fun modelCloseFailureRetainsTheRuntimeDatabaseAndLeaseUntilARealRetrySucceeds() {
        val probe=LiveModelCleanupProbe("runtime-close")
        RuntimeFixture(File(folder.root,"model-close"),"model-close").use { h->
            h.modelFactory={probe}
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            val errors=LinkedBlockingQueue<Throwable>()
            runtime.sessions.subscribe(object:com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener {
                override fun error(sessionId:String,failure:Throwable){errors.add(failure)}
            })
            try {
                runtime.sessions.prompt(runtime.masterId,"cleanup","Finish once",DeliveryMode.Queue).toCompletableFuture().get(5,TimeUnit.SECONDS)
                assertNotNull(errors.poll(5,TimeUnit.SECONDS));assertTrue(probe.resource.isAlive)
                assertThrows("A failed model cleanup must not close the Runtime as though it exited",ExecutionException::class.java){runtime.stop().get(8,TimeUnit.SECONDS)}
                assertTrue(probe.resource.isAlive)
                assertEquals(runtime.masterId,runtime.store.get("master-id"))
                assertNotNull(runtime.inbox.session(runtime.masterId))
                assertThrows(IllegalStateException::class.java){WorkspaceStateLease.acquire(h.stateDirectory)}
                probe.allowClose.set(true);runtime.stop().get(8,TimeUnit.SECONDS)
                assertFalse(probe.resource.isAlive)
                WorkspaceStateLease.acquire(h.stateDirectory).use{it.requireHeld()}
            } finally {probe.forceClose()}
        }
    }
    @Test fun workspaceStopClosesRetainedSessionOnLibraryOrGrantChange() {
        RuntimeFixture(File(folder.root,"switch-library"),"switch-library").use { h ->
            val opens=AtomicInteger();val closes=AtomicInteger()
            h.modelFactory={
                opens.incrementAndGet()
                object:ModelSession {
                    override val binding=ModelBinding("fixture","persistent","fixture")
                    override val reusableAcrossTurns=true
                    override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
                    override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit) {
                        input.cancellation.ensureActive()
                        emit(ChatStreamEvent.Content("完成"));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)
                    }
                    override fun importContinuation(value:ModelContinuation) {}
                    override fun exportContinuation():ModelContinuation?=null
                    override fun close(){closes.incrementAndGet()}
                }
            }
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            val output=CompletableFuture<Unit>()
            runtime.sessions.subscribe(object:com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener {
                override fun output(sessionId:String,text:String){if(sessionId==runtime.masterId)output.complete(Unit)}
            })
            runtime.sessions.prompt(runtime.masterId,"first","第一条消息",DeliveryMode.Steer).toCompletableFuture().get(8,TimeUnit.SECONDS)
            output.get(8,TimeUnit.SECONDS)
            runtime.sessions.whenIdle(runtime.masterId).toCompletableFuture().get(8,TimeUnit.SECONDS)
            assertEquals(1,opens.get());assertEquals(0,closes.get())
            runtime.stop().get(8,TimeUnit.SECONDS)
            assertEquals("workspace stop (library switch or revoked grant) must close the retained session",1,closes.get())
        }
    }

    @Test fun aFailedFinalDisposerRetainsDatabasesAndLeaseUntilItsRetryReallyCloses() {
        val probe=LiveModelCleanupProbe("final-disposer")
        RuntimeFixture(File(folder.root,"final-disposer"),"final-disposer").use { h->
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            // Fault injection at the actual Runtime-owned disposer boundary; no alternate shutdown implementation.
            val field=WorkspaceRuntime::class.java.getDeclaredField("disposers").apply{isAccessible=true}
            @Suppress("UNCHECKED_CAST") val owned=field.get(runtime) as MutableList<AutoCloseable>
            owned.add(probe)
            val trace=mutableListOf(h.observation("RT01","Ready"))
            try {
                val stopped=runtime.stop();trace+=h.observation("RT04","Stopping",stopped)
                assertThrows(ExecutionException::class.java){stopped.get(8,TimeUnit.SECONDS)}
                assertTrue(probe.resource.isAlive)
                assertEquals("Final disposer failure must keep the Store open",runtime.masterId,runtime.store.get("master-id"))
                assertNotNull(runtime.inbox.session(runtime.masterId));assertFalse(runtime.control.isShutdown)
                assertThrows(IllegalStateException::class.java){WorkspaceStateLease.acquire(h.stateDirectory)}
                trace+=h.observation("RT07","Stopping",stopped).put("resourceAlive",probe.resource.isAlive).put("databaseReadable",true)
                probe.allowClose.set(true);val retried=runtime.stop();retried.get(8,TimeUnit.SECONDS)
                assertFalse(probe.resource.isAlive);WorkspaceStateLease.acquire(h.stateDirectory).use{it.requireHeld()}
                trace+=h.observation("RT06","Closed",retried).put("resourceAlive",probe.resource.isAlive)
                h.trace("disposer-retry",trace)
            } finally {probe.forceClose()}
        }
    }
    @Test fun anEscapedSourceCallbackCannotWriteEvenOnTheRuntimeControlThread() {
        RuntimeFixture(File(folder.root, "stale-source"), "stale-source").use { h ->
            val runtime = h.open()
            runtime.ready.get(8, TimeUnit.SECONDS)
            val later = runtime.receiveFromSource { receive -> receive }.get(5, TimeUnit.SECONDS)
            val trigger = Trigger("late", "assistant", listOf(ThreadRef("assistant", "late")),
                ActorRef("assistant", "person"), true, instantTime(java.time.Instant.now()), "Late input", emptyMap())
            runtime.command {
                assertThrows(IllegalStateException::class.java) { later(trigger) }
                assertNull(runtime.store.triggers.get(trigger.id))
            }.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun sourceToMainModelToWorkerToolAndReplyUsesTheActualRuntimeAndDatabases() {
        RuntimeFixture(File(folder.root,"one"),"one").use { h->
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            val trace=mutableListOf(h.observation("RT01","Ready"))
            val receipt=runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            assertEquals(AssistantReceiveResult.stored,receipt.received)
            val message=h.delivered.get(10,TimeUnit.SECONDS)
            assertEquals(h.reference.conversationId,message.channel.address["conversationId"])
            assertEquals(h.reference.messageId,message.channel.address["originMessageId"])
            assertEquals("Result for one",message.text)
            val ticket=runtime.command{runtime.store.tickets.list().single()}.get(5,TimeUnit.SECONDS)
            assertEquals("completed",ticket.ended!!.outcome)
            assertEquals("artifact for one",File(ticket.execution!!.directory,"result.txt").readText())
            assertEquals("sent",runtime.command{runtime.outbox.status(message.id)}.get(5,TimeUnit.SECONDS))
            assertTrue(h.modelRequests.get()>=4);assertEquals(1,h.writes.get())
            val duplicate=runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            assertEquals(AssistantReceiveResult.duplicate,duplicate.received)
            assertEquals(1,runtime.command{runtime.store.tickets.list().size}.get(5,TimeUnit.SECONDS))
            val blocked=CountDownLatch(1);val entered=CountDownLatch(1)
            runtime.command { entered.countDown();blocked.await();Unit }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val stopped=runtime.stop()
            trace+=h.observation("RT04","Stopping",stopped)
            blocked.countDown();stopped.get(8,TimeUnit.SECONDS)
            trace+=h.observation("RT06","Closed",stopped)
            h.trace("completed",trace)
        }
    }
    @Test fun independentWorkspaceRuntimesNeverShareExecutionFilesOrReceipts() {
        RuntimeFixture(File(folder.root,"alpha"),"alpha").use { a->
            RuntimeFixture(File(folder.root,"beta"),"beta").use { b->
                val one=a.open();val two=b.open()
                CompletableFuture.allOf(one.ready,two.ready).get(8,TimeUnit.SECONDS)
                one.submitAssistant(a.reference, RuntimeFixture.REQUEST_BRIEF, a).get(5,TimeUnit.SECONDS)
                two.submitAssistant(b.reference, RuntimeFixture.REQUEST_BRIEF, b).get(5,TimeUnit.SECONDS)
                assertEquals("Result for alpha",a.delivered.get(10,TimeUnit.SECONDS).text)
                assertEquals("Result for beta",b.delivered.get(10,TimeUnit.SECONDS).text)
                val first=one.command{one.store.tickets.list().single()}.get(5,TimeUnit.SECONDS)
                val second=two.command{two.store.tickets.list().single()}.get(5,TimeUnit.SECONDS)
                assertNotEquals(first.execution!!.directory,second.execution!!.directory)
                assertEquals("artifact for alpha",File(first.execution!!.directory,"result.txt").readText())
                assertEquals("artifact for beta",File(second.execution!!.directory,"result.txt").readText())
                assertEquals(1,a.receiptCount());assertEquals(1,b.receiptCount())
            }
        }
    }
    @Test fun stopRetainsTheStateLockUntilTheActualBlockedToolReturns() {
        val release=CountDownLatch(1)
        RuntimeFixture(File(folder.root,"blocked"),"blocked",release=release).use { h->
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            assertTrue(h.toolEntered.await(8,TimeUnit.SECONDS))
            val closed=runtime.stop()
            try {
                assertTrue("Stop must reach the blocked tool before its test gate opens",h.toolCancelled.await(8,TimeUnit.SECONDS))
                assertFalse(closed.isDone)
                assertThrows(IllegalStateException::class.java){WorkspaceStateLease.acquire(h.stateDirectory)}
                assertEquals(0,h.writes.get())
            } finally { release.countDown() }
            closed.get(8,TimeUnit.SECONDS)
            WorkspaceStateLease.acquire(h.stateDirectory).use{it.requireHeld()}
            assertEquals(0,h.writes.get());assertTrue(h.closedModels.get()>0)
        }
    }
    @Test fun pendingConfigurationStoresIncomingFactsWithoutStartingAModel() {
        RuntimeFixture(File(folder.root,"paused"),"paused",configured=false).use { h->
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            val trace=mutableListOf(h.observation("RT02","Paused"))
            assertEquals(AssistantReceiveResult.stored,runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS).received)
            assertEquals(0,h.modelRequests.get());assertFalse(runtime.sessions.exists(runtime.masterId))
            val gate=CountDownLatch(1);val entered=CountDownLatch(1)
            runtime.command{entered.countDown();gate.await();Unit};assertTrue(entered.await(3,TimeUnit.SECONDS))
            val stopping=runtime.stop();trace+=h.observation("RT05","Stopping",stopping)
            gate.countDown();stopping.get(8,TimeUnit.SECONDS)
            trace+=h.observation("RT06","Closed",stopping);h.trace("paused",trace)
        }
    }
    @Test fun constructorFailureClosesItsDatabaseAndReleasesTheDirectoryLock() {
        RuntimeFixture(File(folder.root,"failed"),"failed",failModelFactory=true).use { h->
            assertThrows(IllegalStateException::class.java){h.open()}
            val trace=listOf(h.observation("RT03","Closed"))
            WorkspaceStateLease.acquire(h.stateDirectory).use{it.requireHeld()}
            Store(JdbcSqliteDatabase(File(h.stateDirectory,"orchestrator.sqlite"))).use{assertEquals(h.initialSettings,it.settings())}
            h.trace("initialization-failed",trace)
        }
    }
    @Test fun reopeningCompletedWorkDoesNotStartAnUnrequestedMainTurnOrRepeatATool() {
        RuntimeFixture(File(folder.root,"reopen"),"reopen").use { h->
            var runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            h.delivered.get(10,TimeUnit.SECONDS)
            runtime.sessions.whenIdle(runtime.masterId).toCompletableFuture().get(5,TimeUnit.SECONDS)
            runtime.close()
            val requests=h.modelRequests.get()
            runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.pump().get(5,TimeUnit.SECONDS);runtime.idle().get(5,TimeUnit.SECONDS)
            assertEquals(requests,h.modelRequests.get())
            assertEquals(1,h.writes.get());assertEquals(1,h.receiptCount())
            assertEquals("completed",runtime.command{runtime.store.tickets.list().single().ended!!.outcome}.get(5,TimeUnit.SECONDS))
        }
    }
    @Test fun supervisorDeclineReturnsItsReasonToTheConversation() {
        RuntimeFixture(File(folder.root,"decline"),"decline").use { h->
            h.declineReason="这件事不属于这个工作区"
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            val delivered=h.awaitDelivery{it.optString("kind")=="declined"}
            assertTrue("Decline must explain the decision",delivered.getString("text").contains("未受理"))
            assertTrue("Decline must carry the supervisor's reason",delivered.getString("text").contains("这件事不属于这个工作区"))
            assertTrue("A declined hand-off creates no ticket",
                runtime.command{runtime.store.tickets.list().isEmpty()}.get(5,TimeUnit.SECONDS))
        }
    }
    @Test fun aWorkerFailureRetriesOnceWithoutAFailureMessageAndThenCompletes() {
        RuntimeFixture(File(folder.root,"retry-ok"),"retry-ok").use { h->
            h.workerFailures.set(1)
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            val ticket=h.awaitTicket(runtime){it.ended?.outcome=="completed"}
            assertEquals(2,ticket.assignments.size)
            assertEquals("autoRetry",ticket.assignments[0].endedReason)
            assertEquals("failed",ticket.assignments[0].report!!.state)
            assertEquals("ready",ticket.assignments[1].report!!.state)
            assertTrue("The first failure must not reach the conversation",
                h.savedDeliveries().none{it.optString("kind")=="failed"||it.optString("text").startsWith("失败")})
            h.awaitDelivery{it.optString("text")=="Result for retry-ok"}
        }
    }
    @Test fun theSecondFailureEndsTheTicketAndReturnsItsReasonOnce() {
        RuntimeFixture(File(folder.root,"retry-fail"),"retry-fail").use { h->
            h.workerFailures.set(2)
            val runtime=h.open();runtime.ready.get(8,TimeUnit.SECONDS)
            runtime.submitAssistant(h.reference, RuntimeFixture.REQUEST_BRIEF, h).get(5,TimeUnit.SECONDS)
            val ticket=h.awaitTicket(runtime){it.ended?.outcome=="failed"}
            assertEquals(2,ticket.assignments.size)
            assertEquals("autoRetry",ticket.assignments[0].endedReason)
            assertEquals("failed",ticket.assignments[1].report!!.state)
            assertTrue("The terminal reason must be the last failure",
                ticket.ended!!.reason!!.contains("第2次出错"))
            val delivered=h.awaitDelivery{it.optString("kind")=="failed"}
            assertTrue(delivered.getString("text").contains("失败"))
            assertTrue(delivered.getString("text").contains("第2次出错"))
            runtime.idle().get(5,TimeUnit.SECONDS)
            assertEquals("No further automatic retry after the second failure",
                2,runtime.command{runtime.store.tickets.list().single().assignments.size}.get(5,TimeUnit.SECONDS))
            assertEquals("Only one failure message is saved",
                1,h.savedDeliveries().count{it.optString("kind")=="failed"})
        }
    }
    @Test fun anUnconfirmedShutdownKeepsTheLockUntilItsOwningProcessExits() {
        val root=File(folder.root,"unconfirmed")
        val paths=linkedSetOf<String>()
        System.getProperty("java.class.path").split(File.pathSeparator).filter{it.isNotBlank()}.forEach(paths::add)
        var loader:ClassLoader?=RuntimeBarrierProbe::class.java.classLoader
        while(loader!=null) {
            if(loader is URLClassLoader)loader.urLs.filter{it.protocol=="file"}.forEach{paths+=File(it.toURI()).path}
            loader=loader.parent
        }
        require(paths.isNotEmpty()){"Test runtime classpath was not available"}
        val java=File(System.getProperty("java.home"),"bin/"+if(System.getProperty("os.name").startsWith("Windows"))"java.exe" else "java")
        val evidence=System.getProperty("workspaceRuntimeEvidence")?.let{File(it).apply{mkdirs()}} ?: folder.root
        val stderr=File(evidence,"unconfirmed-child-stderr.txt")
        val builder=ProcessBuilder(java.path,"-cp",paths.joinToString(File.pathSeparator),RuntimeBarrierProbe::class.java.name,root.path)
            .redirectError(stderr)
        File(evidence,"unconfirmed-child-command.json").writeText(JSONArray(builder.command()).toString(2))
        System.getProperty("workspaceRuntimeEvidence")?.let{builder.environment()["SUPERAGENT_RUNTIME_EVIDENCE"]=it}
        val child=builder.start();val reader=Executors.newSingleThreadExecutor()
        try {
            val line=try {reader.submit<String?>{child.inputStream.bufferedReader().readLine()}.get(20,TimeUnit.SECONDS)}
                catch(failure:Exception){throw AssertionError("Child did not report STOP_UNCONFIRMED; alive="+child.isAlive+"; stderr="+stderr.readText(),failure)}
            File(evidence,"unconfirmed-child-stdout.txt").writeText(line.orEmpty())
            assertEquals("STOP_UNCONFIRMED",line);assertTrue(child.isAlive)
            val competing=runCatching {WorkspaceStateLease.acquire(File(root,"runtime")).use{it.requireHeld()}}
            assertTrue("A distinct process must still be refused after the owner's local reentry probes",competing.exceptionOrNull() is IllegalStateException)
            val lockObservation=JSONObject().put("ownerAlive",child.isAlive).put("externalAcquireRefused",competing.isFailure)
            child.outputStream.bufferedWriter().use{it.write("exit\n");it.flush()}
            assertTrue(child.waitFor(8,TimeUnit.SECONDS));assertEquals(0,child.exitValue())
            WorkspaceStateLease.acquire(File(root,"runtime")).use{it.requireHeld();lockObservation.put("acquiredAfterOwnerExit",true)}
            lockObservation.put("ownerExitCode",child.exitValue())
            File(evidence,"unconfirmed-child-lock.json").writeText(lockObservation.toString(2))
        } finally {
            if(child.isAlive)child.destroyForcibly()
            assertTrue(child.waitFor(8,TimeUnit.SECONDS));reader.shutdownNow();assertTrue(reader.awaitTermination(5,TimeUnit.SECONDS))
        }
    }
}

/** Only the external model and authenticated Source are fixtures. Engine/queues/sessions/tools/file writes are real. */
private class RuntimeFixture(private val root:File,private val workspaceId:String,
    private val configured:Boolean=true,private val failModelFactory:Boolean=false,private val release:CountDownLatch?=null,
    private val failBackgroundStop:Boolean=false):
    WorkspaceRuntimeHost,AssistantIngressHost,AutoCloseable {
    val reference=AssistantMessageRef("library","conversation","request")
    private val workspace=AssistantWorkspaceRef(workspaceId,"binding-"+workspaceId)
    val stateDirectory=File(root,"runtime")
    val initialSettings=SuperAgentSettings(policy=PolicyConfig(sources=mapOf("assistant" to SourcePolicy(allowed=listOf(AllowedSender("person"))))))
    val delivered=CompletableFuture<OutboundMessage>()
    val deliveredMessages=CopyOnWriteArrayList<OutboundMessage>()
    var declineReason:String?=null
    val workerFailures=java.util.concurrent.atomic.AtomicInteger()
    val writes=AtomicInteger();val modelRequests=AtomicInteger();val closedModels=AtomicInteger();val toolEntered=CountDownLatch(1);val toolCancelled=CountDownLatch(1)
    private val io=Executors.newCachedThreadPool()
    private val source=JdbcSqliteDatabase(File(root,"conversation.sqlite"))
    private var active:WorkspaceRuntime?=null
    var modelFactory:((SessionInfo)->ModelSession)?=null
    init { source.transaction{
        it.execute("CREATE TABLE original(id TEXT PRIMARY KEY, body TEXT NOT NULL, at INTEGER NOT NULL)")
        it.execute("INSERT INTO original VALUES(?,?,?)",reference.messageId,"Write one result for "+workspaceId,1796083200000L)
        it.execute("CREATE TABLE delivery(id TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }}
    fun open():WorkspaceRuntime=WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,stateDirectory,initialSettings),this).also{active=it}
    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)
    override fun configured()=configured
    override fun checkWorkspace(workspace:AssistantWorkspaceRef){require(workspace==this.workspace)}
    override fun environment(ticket:Ticket)=emptyMap<String,String>()
    override fun sourceLink(trigger:Trigger)=CompletableFuture.completedFuture(emptyMap<String,String>())
    override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> =
        CompletableFuture<String>().also{it.completeExceptionally(IllegalArgumentException("No repository resource in this fixture"))}
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject){}
    override fun background(runtime:WorkspaceRuntime):WorkerBackground {
        val native=NativeWorkerBackground(runtime.sessions,null,null,runtime.control)
        return if(!failBackgroundStop)native else object:WorkerBackground by native {
            override fun stopBackground(sessionId:String,reason:String,keepInbox:Boolean):CompletionStage<Unit> =
                CompletableFuture<Unit>().also{it.completeExceptionally(IllegalStateException("External service did not confirm exit"))}
        }
    }
    override fun directories(runtime:WorkspaceRuntime)=NativeWorkspaceDirectories(object:WorkspaceCommands {
        override fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit> =
            CompletableFuture<Unit>().also{it.completeExceptionally(IllegalArgumentException("Fixture has no configured prepare command"))}
        override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit> {
            signal.ensureActive();check(File(directory).isDirectory&&File(directory).canWrite())
            return CompletableFuture.completedFuture(Unit)
        }
    },io,runtime.control)
    override fun sourceKinds(runtime:WorkspaceRuntime)=listOf(SourceKind("assistant",Localized("对话","Chat"),Localized("",""),{it},
        scope={meta,_->ScopeResult(meta["workspaceId"]==workspaceId)},channel=object:SourceChannel {
            override fun send(message:OutboundMessage):CompletionStage<SendResult> {
                source.transaction{it.execute("INSERT OR IGNORE INTO delivery VALUES(?,?)",message.id,message.toJson().toString())}
                deliveredMessages.add(message)
                delivered.complete(message)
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
    override fun modelHost(runtime:WorkspaceRuntime):NativeSessionsHost {
        check(!failModelFactory){"model factory failed"}
        return object:NativeSessionsHost {
            override fun checkActive(info:SessionInfo){check(info.directory.startsWith(stateDirectory.canonicalPath))}
            override fun systemPrompt(info:SessionInfo)="Execute the supplied isolated runtime test request using declared tools."
            override fun openModel(info:SessionInfo):ModelSession=modelFactory?.invoke(info) ?: object:ModelSession {
                override val binding=ModelBinding("fixture","runtime-test",workspaceId)
                override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
                override fun importContinuation(value:ModelContinuation){}
                override fun exportContinuation():ModelContinuation?=null
                override fun close(){closedModels.incrementAndGet()}
                override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit) {
                    input.cancellation.ensureActive();modelRequests.incrementAndGet()
                    val results=input.messages.filter{it.role==Role.TOOL}.mapNotNull{it.toolCallId}.toSet()
                    fun call(id:String,name:String,args:JSONObject) {
                        emit(ChatStreamEvent.ToolCallDelta(0,id,name,args.toString()));emit(ChatStreamEvent.Finished("tool_calls"));emit(ChatStreamEvent.Done)
                    }
                    if(info.role==SessionRole.worker) {
                        val generation=active?.store?.tickets?.list()?.singleOrNull()?.assignments?.size ?: 1
                        val fileCall="file-call-$generation";val reportCall="report-call-$generation"
                        if(fileCall !in results){call(fileCall,"write_result",JSONObject().put("text","artifact for "+workspaceId));return}
                        if(reportCall !in results){call(reportCall,"report_result",JSONObject());return}
                    } else for(message in input.messages.asReversed().filter{it.role==Role.USER}) {
                        val value=runCatching{JSONObject(message.content.orEmpty())}.getOrNull()?:continue
                        if(value.optString("kind")=="candidate") {
                            val id=value.getString("trigger_id")
                            if(declineReason!=null) {
                                if("ignore-"+id !in results){call("ignore-"+id,"ignore_request",JSONObject().put("trigger_id",id));return}
                            } else if("route-"+id !in results){call("route-"+id,"accept_request",JSONObject().put("trigger_id",id));return}
                        }
                        if(value.optString("kind")=="worker_report") {
                            val id=value.getJSONObject("ticket").getString("ticket_id")
                            if("reply-"+id !in results){call("reply-"+id,"reply_result",JSONObject().put("ticket_id",id));return}
                        }
                    }
                    emit(ChatStreamEvent.Content("Finished"));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)
                }
            }
            override fun tools(info:SessionInfo,cancellation:CancelSignal)=object:HarnessTools {
                override fun declarations()=if(info.role==SessionRole.worker)listOf(
                    ToolSpec("write_result","Write isolated result",listOf(ToolParam("text","Text"))),ToolSpec("report_result","Report result",emptyList()))
                else listOf(ToolSpec("accept_request","Accept request",listOf(ToolParam("trigger_id","ID"))),
                    ToolSpec("ignore_request","Decline request",listOf(ToolParam("trigger_id","ID"))),
                    ToolSpec("reply_result","Reply result",listOf(ToolParam("ticket_id","ID"))))
                override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult {
                    cancellation.ensureActive()
                    val args=JSONObject(call.arguments)
                    val output=when(call.name) {
                        "accept_request"->runtime.mainCommand{it.decide(args.getString("trigger_id"),Outcome.Accept(
                            "Write result","Write one isolated result",AssessmentReason.Words("The user requested this"),name="write-result"))}.get(5,TimeUnit.SECONDS).toJson().toString()
                        "ignore_request"->runtime.mainCommand{it.decide(args.getString("trigger_id"),
                            Outcome.Ignore(AssessmentReason.Words(requireNotNull(declineReason))))}.get(5,TimeUnit.SECONDS).toJson().toString()
                        "write_result"->{
                            cancellation.onCancel {toolCancelled.countDown()}.use {
                                toolEntered.countDown();release?.await();cancellation.ensureActive()
                            }
                            File(info.directory,"result.txt").writeText(args.getString("text"));writes.incrementAndGet();"written"
                        }
                        "report_result"->runtime.command {
                            runtime.store.atomic {
                                val ticketId=requireNotNull(ticketOfSession(info.id))
                                val attempt=runtime.store.tickets.get(ticketId)?.assignments?.size ?: 1
                                val fail=workerFailures.getAndUpdate{ if(it>0) it-1 else 0 }>0
                                val report=if(fail) WorkerReport("failed","第${attempt}次出错") else WorkerReport("ready","Result for "+workspaceId)
                                val ticket=runtime.engine.report(ticketId,report)
                                if(report.state!="failed")reportRelay(ticket,report)?.let(runtime::relay)
                                ticket.toJson().toString()
                            }
                        }.get(5,TimeUnit.SECONDS)
                        "reply_result"->runtime.mainCommand{it.reply(ReplyRequest("result","Result for "+workspaceId,ticketId=args.getString("ticket_id")))}
                            .get(5,TimeUnit.SECONDS).toJson().toString()
                        else->error("Unexpected tool")
                    }
                    return HarnessToolResult(output,true)
                }
            }
        }
    }
    companion object { const val REQUEST_BRIEF = "把实验室这次的核对结果整理成一份完整说明，写明发现和需要确认的地方。" }

    fun receiptCount()=source.withSession{it.query("SELECT COUNT(*) FROM delivery").single().long(0).toInt()}
    fun savedDeliveries():List<JSONObject> = source.withSession{it.query("SELECT value FROM delivery ORDER BY rowid").map{row->JSONObject(row.text(0))}}
    fun awaitDelivery(predicate:(JSONObject)->Boolean):JSONObject {
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(6)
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
    fun observation(event:String,state:String,stop:CompletableFuture<Unit>?=null):JSONObject {
        val available=try{WorkspaceStateLease.acquire(stateDirectory).use{it.requireHeld()};true}catch(_:IllegalStateException){false}
        return JSONObject().put("event",event).put("state",state).put("proof",JSONObject().put("lockAvailable",available).put("stopFailed",stop?.isCompletedExceptionally?:false)
            .put("stopCompleted",stop?.isDone?:false).put("modelRequests",modelRequests.get()).put("modelCloses",closedModels.get())
            .put("health",active?.board?.all?.get("runtime")?.state?:JSONObject.NULL))
    }
    fun trace(name:String,trace:List<JSONObject>) {
        (System.getProperty("workspaceRuntimeEvidence")?:System.getenv("SUPERAGENT_RUNTIME_EVIDENCE"))?.let { path->
            File(path).mkdirs();File(path,name+".json").writeText(JSONObject().put("trace",JSONArray(trace)).toString(2))
        }
    }
    override fun close() {
        release?.countDown()
        try {active?.close()} finally {source.close();io.shutdownNow();check(io.awaitTermination(5,TimeUnit.SECONDS))}
    }
}

/** A failed native barrier intentionally retains its resources; its test owner exits the whole child process. */
object RuntimeBarrierProbe {
    @JvmStatic fun main(arguments:Array<String>) {
        val host=RuntimeFixture(File(arguments.single()),"unconfirmed",failBackgroundStop=true)
        val runtime=host.open();runtime.ready.get(8,TimeUnit.SECONDS)
        val trace=mutableListOf(host.observation("RT01","Ready"))
        runtime.submitAssistant(host.reference, RuntimeFixture.REQUEST_BRIEF, host).get(5,TimeUnit.SECONDS);host.delivered.get(10,TimeUnit.SECONDS)
        val stop=runtime.stop();trace+=host.observation("RT04","Stopping",stop)
        try {stop.get(8,TimeUnit.SECONDS);error("Unconfirmed stop was accepted")} catch(expected:ExecutionException) {
            expected.printStackTrace(System.err)
            val causes=mutableListOf<Throwable>()
            val seen=java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable,Boolean>())
            fun collect(value:Throwable?) {if(value!=null && seen.add(value)){causes+=value;collect(value.cause);value.suppressed.forEach(::collect)}}
            collect(expected)
            check(causes.any{it.message?.contains("External service did not confirm exit")==true}) {
                "Stop failed without the configured native barrier failure: "+causes.joinToString {it.toString()}
            }
        }
        trace+=host.observation("RT07","Stopping",stop);host.trace("shutdown-failed",trace)
        println("STOP_UNCONFIRMED");System.out.flush();readlnOrNull()
        kotlin.system.exitProcess(0)
    }
}
