package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.storage.QueryTelemetry
import com.mindtravel.reduction.runtime.api.storage.writeMetric
import com.mindtravel.reduction.plugin.model.support.CompletionsModelSession

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WholeTaskTurn
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class SuperAgentNativeSessionsTest {
    @get:Rule val folder=TemporaryFolder()
    private val info=SessionInfo("worker-one","/isolated/workspace","Test work",SessionRole.worker)
    @Test fun mainSessionKeepsTheNativeNetworkRetryBeforeAnyVisibleOutput() {
        Fixture().use { h->
            val attempts=AtomicInteger()
            h.action={_,emit->if(attempts.incrementAndGet()<3)throw NetworkException("temporary transport failure")else reply(emit)}
            val master=info.copy(id="master",role=SessionRole.orchestrator)
            get(h.sessions.ensure(master))
            get(h.sessions.prompt(master.id,"request","hello",DeliveryMode.Steer))
            assertEquals("Done",h.outputs.poll(7,TimeUnit.SECONDS))
            get(h.sessions.whenIdle(master.id))
            assertEquals(3,h.modelCalls.get());assertTrue(h.errors.isEmpty())
            assertEquals(listOf(2,3),h.retryStates.map { it.getInt("attempt") })
            assertTrue(h.retryStates.all { it.getInt("maximumAttempts")==3 && it.getString("provider")=="fixture" })
            assertTrue(h.requestRetryStates.all { it==null })
            assertNull(h.inbox.state(master.id,"model-retry"))
            assertEquals(listOf(listOf(h.sessions.promptedId("request"))),h.adopted.toList())
            assertFalse(h.sessions.needsResume(master.id))
        }
    }
    @Test fun failureStateSurvivesForReadbackAndSuccessClearsItWithoutPersistingRawSecretsByDefault() {
        Fixture().use { h->
            val master=info.copy(id="master",role=SessionRole.orchestrator)
            h.action={_,_->throw IllegalStateException("API key sk-fixture-secret was rejected")}
            get(h.sessions.ensure(master));get(h.sessions.prompt(master.id,"request","hello",DeliveryMode.Steer))
            assertNotNull(h.errors.poll(5,TimeUnit.SECONDS));get(h.sessions.whenIdle(master.id))
            val failed=JSONObject(requireNotNull(h.inbox.state(master.id,"last-error")))
            assertEquals("IllegalStateException",failed.getString("type"))
            assertFalse(failed.toString().contains("sk-fixture-secret"));assertTrue(failed.has("at"))
            h.action={_,emit->reply(emit)}
            get(h.sessions.resume(master.id));assertEquals("Done",h.outputs.poll(5,TimeUnit.SECONDS))
            get(h.sessions.whenIdle(master.id));assertNull(h.inbox.state(master.id,"last-error"))
        }
    }
    @Test fun completedEmptyResponsesOnlyEndAConfirmedMainRoutingTurn() {
        for(case in listOf("accepted","first","new-input","refused","refusal","incomplete","worker","release-failed")) Fixture().use { h->
            val session=info.copy(id="route-"+case,role=if(case=="worker")SessionRole.worker else SessionRole.orchestrator)
            val requests=AtomicInteger()
            val leases=AtomicInteger()
            h.specs=listOf(ToolSpec("orchestrator_route","Route the test candidate",emptyList()))
            h.tool={
                if(case=="new-input") h.send("New candidate","new",DeliveryMode.Steer,session.id)
                val row=if(case=="refused") JSONObject().put("refused","denied") else JSONObject().put("decision","accept")
                if(case!="refused")File(h.root,"route-receipt").writeText("committed")
                HarnessToolResult(JSONObject().put("results",JSONArray().put(row)).toString(),true)
            }
            val releaseAllowed=AtomicBoolean(case!="release-failed")
            h.factory={ LeaseFixtureModelSession(case,requests,leases,releaseAllowed){h.closes.incrementAndGet()} }
            try {
                get(h.sessions.ensure(session))
                h.send("Candidate","route",DeliveryMode.Steer,session.id)
                if(case=="release-failed") assertNotNull(h.errors.poll(5,TimeUnit.SECONDS)) else h.idle(session.id)
                val status=JSONObject(requireNotNull(h.inbox.state(session.id,"turn-status")))
                assertEquals(case,if(case=="accepted")"completed" else "failed",status.getString("state"))
                assertEquals(case,case=="accepted","model.completed_without_output" in h.observed)
                assertEquals(case,if(case=="first")0 else 1,h.toolCalls.get())
                assertEquals(case,if(case=="first")1 else 2,requests.get())
                assertTrue(h.outputs.isEmpty())
                val history=h.inbox.messages(session.id,SessionBox.history)
                assertFalse(history.any { it.message().optString("role")=="assistant" && it.message().optJSONArray("toolCalls")?.length()==0 })
                if(case=="accepted") {
                    assertTrue(h.errors.isEmpty());assertEquals(1,leases.get())
                    assertEquals("committed",File(h.root,"route-receipt").readText())
                    assertTrue(history.any { it.message().optString("role")=="tool" })
                    assertFalse(h.sessions.needsResume(session.id))
                    h.trace.last().getJSONObject("proof").put("quietRouting",JSONObject().put("confirmed",true)
                        .put("modelRequests",requests.get()).put("releaseReceipts",leases.get())
                        .put("toolResults",history.count { it.message().optString("role")=="tool" })
                        .put("turnStatus",status.getString("state")))
                    record("quiet-route",h.trace.toList())
                }
                if(case=="new-input")assertTrue(history.any{it.message().optString("content")=="New candidate"})
                if(case=="release-failed")assertTrue(status.getBoolean("cleanupPending"))
            } finally { releaseAllowed.set(true) }
        }
    }
    private fun calls(emit:(ChatStreamEvent)->Unit,id:String="write-1",complete:Boolean=true) {
        emit(ChatStreamEvent.ToolCallDelta(0,id,"write_file","{}"))
        emit(ChatStreamEvent.Finished("tool_calls"));if(complete)emit(ChatStreamEvent.Done)
    }
    private fun reply(emit:(ChatStreamEvent)->Unit,text:String="Done") {
        emit(ChatStreamEvent.Content(text));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)
    }
    private fun <T> get(stage:CompletionStage<T>):T=stage.toCompletableFuture().get(8,TimeUnit.SECONDS)
    private fun record(name:String,trace:List<JSONObject>) {
        System.getProperty("nativeSessionEvidence")?.let { target->
            File(target).mkdirs();File(target,"$name.json").writeText(JSONObject().put("case",name).put("trace",JSONArray(trace)).toString(2))
        }
    }
    private fun edge(event:String,state:String,proof:JSONObject)=JSONObject().put("event",event).put("state",state).put("proof",proof)
    private fun messageDigest(message: ChatMessage): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(message.toJson().toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    private fun storedMessage(id: String, role: String, content: String? = null,
                              toolCalls: JSONArray = JSONArray(), toolCallId: String? = null,
                              images: JSONArray = JSONArray(), source: JSONObject = JSONObject().put("kind", "dsh-superagent").put("form", "relay")) =
        SessionMessage(id, JSONObject().put("role", role).put("content", content ?: JSONObject.NULL)
            .put("toolCalls", toolCalls).put("toolCallId", toolCallId ?: JSONObject.NULL).put("images", images), source)
    private inner class Fixture(val root:File=folder.newFolder(), val telemetry: QueryTelemetry? = null) : AutoCloseable {
        val inbox=SessionInbox(telemetry?.wrap(JdbcSqliteDatabase(File(root,"session.sqlite"))) ?: JdbcSqliteDatabase(File(root,"session.sqlite")))
        val control=Executors.newSingleThreadExecutor()
        val inputs=CopyOnWriteArrayList<ModelInput>()
        val errors=LinkedBlockingQueue<Throwable>()
        val outputs=LinkedBlockingQueue<String>()
        val observed=CopyOnWriteArrayList<String>()
        val retryStates=CopyOnWriteArrayList<JSONObject>()
        val requestRetryStates=CopyOnWriteArrayList<String?>()
        val adopted=CopyOnWriteArrayList<List<String>>()
        val trace=CopyOnWriteArrayList<JSONObject>()
        private var failed=false
        val closes=AtomicInteger();val modelCalls=AtomicInteger();val toolCalls=AtomicInteger()
        val releases=CopyOnWriteArrayList<CountDownLatch>()
        var action:(ModelInput,(ChatStreamEvent)->Unit)->Unit={_,emit->reply(emit)}
        var listenerHistoryChecks=true
        var tool:(CancelSignal)->HarnessToolResult={ File(root,"work.txt").appendText("write\n");HarnessToolResult("file committed",true) }
        var factory:((SessionInfo)->ModelSession)?=null
        var recovery:(SessionToolIntent)->HarnessToolResult?={null}
        var repeatableCall:(ToolCall)->Boolean={false}
        var specs=listOf(ToolSpec("write_file","Write the isolated file",emptyList()))
        val host=object:NativeSessionsHost {
            override fun openModel(info:SessionInfo):ModelSession = factory?.invoke(info)?:object:ModelSession {
                override val binding=ModelBinding("fixture","fixture","fixture")
                override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
                override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit) {
                    modelCalls.incrementAndGet();action(input,emit)
                }
                override fun importContinuation(value:ModelContinuation) {}
                override fun exportContinuation():ModelContinuation?=null
                override fun close() { closes.incrementAndGet() }
            }
            override fun tools(info:SessionInfo,cancellation:CancelSignal)=object:HarnessTools {
                override fun declarations()=specs
                override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult {
                    toolCalls.incrementAndGet();return tool(cancellation)
                }
                override fun repeatable(call:ToolCall)=repeatableCall(call)
            }
            override fun systemPrompt(info:SessionInfo)="Use only the declared isolated tool."
            override fun checkActive(info:SessionInfo) {}
            override fun recoverToolResult(info:SessionInfo,intent:SessionToolIntent)=recovery(intent)
            override fun observe(info:SessionInfo,type:String,data:JSONObject) {
                observed.add(type)
                if(type=="model.retry")retryStates.add(JSONObject(requireNotNull(inbox.state(info.id,"model-retry"))))
            }
            override fun modelRequest(info:SessionInfo,input:ModelInput) {inputs.add(input);requestRetryStates.add(inbox.state(info.id,"model-retry"))}
        }
        val sessions=NativeSessions(inbox,host,control)
        init { sessions.subscribe(object:NativeSessionListener {
            override fun running(sessionId:String) {
                trace.add(edge(if(failed)"NS05" else "NS01","Running",JSONObject().put("running",sessions.running(sessionId))));failed=false
            }
            override fun inputsRead(sessionId:String,messageIds:List<String>) {
                val actual=if(listenerHistoryChecks)inbox.messages(sessionId,SessionBox.history).map {it.id}.toSet()else emptySet()
                if(listenerHistoryChecks)check(actual.containsAll(messageIds));adopted.add(messageIds)
                trace.add(edge("NS02","Running",JSONObject().put("adopted",JSONArray(messageIds)).put("storedHistoryIds",JSONArray(actual))))
            }
            override fun error(sessionId:String,failure:Throwable) {
                errors.add(failure);failed=true;trace.add(edge("NS04","Failed",JSONObject().put("failure",failure.message)))
            }
            override fun idle(sessionId:String,cancelled:Boolean) {
                if(!failed && !cancelled)trace.add(edge("NS03","Idle",JSONObject().put("running",sessions.running(sessionId)).put("modelCloses",closes.get())))
            }
            override fun output(sessionId:String,text:String) {outputs.add(text)}
        });get(sessions.ensure(info)) }
        fun hold()=CountDownLatch(1).also(releases::add)
        fun send(text:String="Work",request:String="input",mode:DeliveryMode=DeliveryMode.Queue,id:String=info.id) = get(sessions.prompt(id,request,text,mode))
        fun idle(id:String=info.id) { get(sessions.whenIdle(id)) }
        override fun close() {
            releases.forEach(CountDownLatch::countDown)
            sessions.close();control.shutdown();check(control.awaitTermination(8,TimeUnit.SECONDS));inbox.close()
        }
    }
    private fun persistentModel(opens:AtomicInteger, closes:AtomicInteger, streamAction:(ModelInput,(ChatStreamEvent)->Unit)->Unit):(SessionInfo)->ModelSession = {
        opens.incrementAndGet()
        object : ModelSession {
            override val binding=ModelBinding("fixture","persistent","fixture")
            override val reusableAcrossTurns=true
            override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
            override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit){streamAction(input,emit)}
            override fun importContinuation(value:ModelContinuation) {}
            override fun exportContinuation():ModelContinuation?=null
            override fun close(){closes.incrementAndGet()}
        }
    }
    @Test fun wholeTaskModelTurnsAreRecordedForTheExecutorAndOrdinaryModelsAreNot() {
        Fixture().use { h ->
            h.send("first","r1");assertEquals("Done",h.outputs.poll(5,TimeUnit.SECONDS));h.idle()
            assertNull("an ordinary model reports with its tools",h.sessions.wholeTaskTurn(info.id))
        }
        Fixture().use { h ->
            var fail=false
            h.factory={ object:ModelSession {
                override val binding=ModelBinding("fixture","whole","fixture")
                override val runsWholeTask=true
                override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.NONE)
                override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit){if(fail)throw IllegalStateException("no progress");reply(emit,"Fixed it")}
                override fun importContinuation(value:ModelContinuation) {}
                override fun exportContinuation():ModelContinuation?=null
                override fun close() {}
            } }
            h.send("first","r1");assertEquals("Fixed it",h.outputs.poll(5,TimeUnit.SECONDS));h.idle()
            assertEquals(WholeTaskTurn(true,"Fixed it"),h.sessions.wholeTaskTurn(info.id))
            fail=true
            h.send("second","r2");h.idle();assertNotNull(h.errors.poll(5,TimeUnit.SECONDS))
            assertEquals("a failed turn never carries the previous result",WholeTaskTurn(false,""),h.sessions.wholeTaskTurn(info.id))
        }
    }
    @Test fun reusableSessionStaysAcrossTurnsUntilRoleRelease() {
        Fixture().use { h ->
            val opens=AtomicInteger();val closes=AtomicInteger();val calls=AtomicInteger()
            h.factory=persistentModel(opens,closes){_,emit->calls.incrementAndGet();reply(emit)}
            h.send("first","r1");assertEquals("Done",h.outputs.poll(5,TimeUnit.SECONDS));h.idle()
            h.send("second","r2");assertEquals("Done",h.outputs.poll(5,TimeUnit.SECONDS));h.idle()
            assertEquals(1,opens.get());assertEquals(2,calls.get());assertEquals(0,closes.get())
            get(h.sessions.release(info.id))
            assertEquals(1,closes.get())
            assertTrue(h.errors.isEmpty())
        }
    }
    @Test fun reusableSessionShutdownClosesRetainedModelWithOwnership() {
        Fixture().use { h ->
            val opens=AtomicInteger();val closes=AtomicInteger()
            h.factory=persistentModel(opens,closes){_,emit->reply(emit)}
            h.send("first","r1");assertEquals("Done",h.outputs.poll(5,TimeUnit.SECONDS));h.idle()
            assertEquals(0,closes.get())
            get(h.sessions.shutdown())
            assertEquals(1,closes.get())
        }
    }
    @Test fun failedReusableSessionIsDiscardedAndNextRequestReportsRebuild() {
        Fixture().use { h ->
            val opens=AtomicInteger();val closes=AtomicInteger()
            val calls=AtomicInteger()
            h.factory=persistentModel(opens,closes){_,emit->
                if(calls.incrementAndGet()==1)throw IllegalStateException("connection gone")
                reply(emit)
            }
            h.send("first","r1")
            assertNotNull(h.errors.poll(5,TimeUnit.SECONDS));h.idle()
            assertEquals(1,opens.get());assertEquals(1,closes.get())
            h.send("second","r2")
            get(h.sessions.resume(info.id))
            assertEquals("Done",h.outputs.poll(5,TimeUnit.SECONDS));h.idle()
            assertEquals(2,opens.get());assertEquals(1,closes.get())
            assertTrue(h.observed.contains("model.session_rebuilt"))
            assertTrue(h.errors.isEmpty())
        }
    }
    @Test fun failedModelCloseKeepsThePhysicalIdleBarrierUntilRepeatedShutdownReallyClosesIt() {
        val probe=LiveModelCleanupProbe("native-cleanup")
        val h=Fixture()
        try {
            h.factory={probe};h.send()
            assertNotNull(h.errors.poll(5,TimeUnit.SECONDS))
            val idle=h.sessions.whenIdle(info.id)
            get(CompletableFuture.runAsync({},h.control))
            assertTrue(probe.resource.isAlive)
            assertFalse("NS08: model.close failed while its resource is alive; whenIdle must not claim exit",idle.isDone)
            val trace=h.trace.filter{it.getString("event") in setOf("NS01","NS02")}.toMutableList()
            trace.add(edge("NS08","CleanupPending",JSONObject().put("resourceAlive",probe.resource.isAlive).put("idleDone",idle.isDone)))
            assertThrows(ExecutionException::class.java){get(h.sessions.shutdown())}
            assertTrue(probe.resource.isAlive);assertFalse(idle.isDone)
            trace.add(edge("NS10","CleanupPending",JSONObject().put("resourceAlive",probe.resource.isAlive).put("idleDone",idle.isDone)))
            val calls=probe.streamCalls.get()
            probe.allowClose.set(true)
            get(h.sessions.shutdown());get(idle)
            assertFalse(probe.resource.isAlive);assertEquals(1,calls);assertEquals(calls,probe.streamCalls.get())
            assertTrue(probe.closeCalls.get()>=3)
            trace.add(edge("NS11","Idle",JSONObject().put("resourceAlive",probe.resource.isAlive).put("idleDone",idle.isDone).put("modelCalls",probe.streamCalls.get())))
            record("cleanup-close",trace)
        } finally { probe.forceClose();h.close() }
    }
    @Test fun cancellationDoesNotTurnFailedModelCleanupIntoACompletedShutdown() {
        val probe=LiveModelCleanupProbe("cancelled-cleanup")
        val h=Fixture();val release=h.hold();probe.streamRelease=release
        try {
            h.factory={probe};h.send();assertTrue(probe.streamEntered.await(5,TimeUnit.SECONDS))
            val idle=h.sessions.whenIdle(info.id)
            val closing=h.sessions.shutdown()
            assertTrue(probe.inputSignal.get()!!.isCancelled)
            val trace=h.trace.filter{it.getString("event") in setOf("NS01","NS02")}.toMutableList()
            trace.add(edge("NS06","Cancelling",JSONObject().put("resourceAlive",probe.resource.isAlive).put("idleDone",idle.isDone)))
            release.countDown();assertThrows(ExecutionException::class.java){get(closing)}
            assertTrue(probe.resource.isAlive);assertFalse(idle.isDone);assertTrue(h.outputs.isEmpty())
            trace.add(edge("NS09","CleanupPending",JSONObject().put("resourceAlive",probe.resource.isAlive).put("idleDone",idle.isDone)))
            probe.allowClose.set(true);get(h.sessions.shutdown());get(idle)
            assertFalse(probe.resource.isAlive);assertEquals(1,probe.streamCalls.get());assertEquals(0,h.toolCalls.get())
            trace.add(edge("NS11","Idle",JSONObject().put("resourceAlive",probe.resource.isAlive).put("idleDone",idle.isDone).put("modelCalls",probe.streamCalls.get())))
            record("cleanup-cancel",trace)
        } finally {release.countDown();probe.forceClose();h.close()}
    }
    @Test fun newTurnsReadCommittedHistoryOnceAndReuseDecodedMessagesAndDigestsAcrossSteps() {
        val results = mutableListOf<JSONObject>()
        for (size in listOf(10, 100, 1000)) {
            val telemetry = QueryTelemetry()
            Fixture(folder.newFolder("native-history-$size"), telemetry).use { f ->
                f.listenerHistoryChecks = false
                f.inbox.atomic {
                    for (i in 0 until size) {
                        check(f.inbox.append(info.id, storedMessage("hist-$i", "user", "历史消息 $i 中文🙂"), SessionBox.history))
                    }
                }
                val turns = mutableListOf<JSONObject>()
                var existing = size
                for (turn in 1..2) {
                    telemetry.reset()
                    val text = "第${turn}轮中文请求🙂"
                    val started = System.nanoTime()
                    f.send(text, "request-$turn")
                    f.idle()
                    val elapsedNs = System.nanoTime() - started
                    val input = f.inputs.last()
                    val historyStatements = telemetry.statements.filter { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }
                    val queryCount = historyStatements.size
                    val historyRows = historyStatements.sumOf { it.rows }
                    assertEquals(existing + 2, input.messages.size)
                    assertEquals(Role.SYSTEM, input.messages.first().role)
                    for (i in 0 until size) assertEquals("历史消息 $i 中文🙂", input.messages[i + 1].content)
                    assertEquals(text, input.messages.last().content)
                    assertEquals(input.messages.size, input.diagnosticSources.length())
                    for (i in input.messages.indices) {
                        val source = input.diagnosticSources.getJSONObject(i)
                        assertEquals(i, source.getInt("messageIndex"))
                        assertEquals(messageDigest(input.messages[i]), source.getString("revision"))
                    }
                    assertEquals("hist-0", input.diagnosticSources.getJSONObject(1).getString("sourceId"))
                    assertEquals("dsh-superagent", input.diagnosticSources.getJSONObject(1).getString("source"))
                    assertEquals("relay", input.diagnosticSources.getJSONObject(1).getString("form"))
                    val requestedId = f.sessions.promptedId("request-$turn")
                    assertEquals(requestedId, input.diagnosticSources.getJSONObject(input.messages.lastIndex).getString("sourceId"))
                    val messageBytes = input.messages.sumOf { it.toJson().toString().toByteArray(Charsets.UTF_8).size }
                    val sourceBytes = input.diagnosticSources.toString().toByteArray(Charsets.UTF_8).size
                    turns.add(JSONObject().put("turn", turn).put("elapsedNs", elapsedNs).put("queryCount", queryCount)
                        .put("historyRows", historyRows).put("modelMessages", input.messages.size)
                        .put("historySql", JSONArray(historyStatements.map { it.sql + " rows=" + it.rows }))
                        .put("messageJsonBytes", messageBytes).put("sourceArrayBytes", sourceBytes))
                    existing += 2
                }
                val metric = JSONObject().put("historySize", size).put("turns", JSONArray(turns))
                writeMetric("item5-native-turns-$size", metric)
                results.add(metric)
            }
        }
        for (result in results) {
            val size = result.getInt("historySize")
            val turns = result.getJSONArray("turns")
            assertEquals("one history query per new turn for $size: $result", listOf(1, 1),
                (0 until turns.length()).map { turns.getJSONObject(it).getInt("queryCount") })
            assertEquals("only newly committed history rows read for $size: $result", listOf(size, 1),
                (0 until turns.length()).map { turns.getJSONObject(it).getInt("historyRows") })
        }
    }

    @Test fun historyCacheKeysOnContentAndSourceNotMessageIdAndHandlesMidTurnInsertion() {
        val telemetry = QueryTelemetry()
        Fixture(folder.newFolder("native-cache-key"), telemetry).use { f ->
            f.listenerHistoryChecks = false
            f.inbox.atomic {
                check(f.inbox.append(info.id, storedMessage("same-id", "user", "第一版 中文",
                    source = JSONObject().put("kind", "source-a").put("form", "first")), SessionBox.history))
                check(f.inbox.append(info.id, storedMessage("same-id", "user", "第二版 中文",
                    source = JSONObject().put("kind", "source-b").put("form", "second")), SessionBox.history))
                check(f.inbox.append(info.id, storedMessage("same-id", "user", "第二版 中文",
                    source = JSONObject().put("kind", "source-c").put("form", "third")), SessionBox.history))
            }
            telemetry.reset()
            f.send("请处理同 ID 不同来源", "same-source")
            f.idle()
            val first = f.inputs.last()
            assertEquals(5, first.messages.size)
            assertEquals(listOf("第一版 中文", "第二版 中文", "第二版 中文"),
                first.messages.subList(1, 4).map { it.content })
            val sources = (1..3).map { first.diagnosticSources.getJSONObject(it) }
            assertEquals(listOf("same-id", "same-id", "same-id"), sources.map { it.getString("sourceId") })
            assertEquals(listOf("source-a", "source-b", "source-c"), sources.map { it.getString("source") })
            assertEquals(listOf("first", "second", "third"), sources.map { it.getString("form") })
            assertNotEquals(sources[0].getString("revision"), sources[1].getString("revision"))
            assertEquals(sources[1].getString("revision"), sources[2].getString("revision"))
            val firstQueries = telemetry.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }

            check(f.inbox.append(info.id, storedMessage("same-id", "user", "第三版 中文",
                source = JSONObject().put("kind", "source-c").put("form", "third")), SessionBox.history))
            telemetry.reset()
            f.send("再处理一次", "same-source-2")
            f.idle()
            val second = f.inputs.last()
            val thirdIndex = second.messages.indexOfLast { it.content == "第三版 中文" }
            assertTrue(thirdIndex > 0)
            val lastHistory = second.diagnosticSources.getJSONObject(thirdIndex)
            assertEquals("same-id", lastHistory.getString("sourceId"))
            assertEquals("source-c", lastHistory.getString("source"))
            assertEquals(messageDigest(second.messages[thirdIndex]), lastHistory.getString("revision"))
            assertNotEquals(sources[2].getString("revision"), lastHistory.getString("revision"))
            val secondQueries = telemetry.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }
            writeMetric("item5-native-same-id", JSONObject().put("sources", JSONArray(sources.map { JSONObject().put("kind", it.getString("source")).put("revision", it.getString("revision")) }))
                .put("changedRevision", lastHistory.getString("revision")).put("queryCounts", JSONArray().put(firstQueries).put(secondQueries)))
            assertEquals(listOf(1, 1), listOf(firstQueries, secondQueries))
        }
        // Steering during a tool step appends to history at the next step and keeps source indexes aligned.
        telemetry.reset()
        Fixture(folder.newFolder("native-steer"), telemetry).use { f ->
            f.listenerHistoryChecks = false
            val entered = CountDownLatch(1); val release = f.hold()
            f.tool = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); HarnessToolResult("工具结果 中文", true) }
            f.action = { input, emit -> if (input.messages.none { it.role == Role.TOOL }) calls(emit) else reply(emit, "完成") }
            f.send("初始中文请求", "steer-1")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            f.send("中途补充中文", "steer-2", DeliveryMode.Steer)
            telemetry.reset()
            release.countDown(); f.idle()
            val second = f.inputs.last()
            assertEquals("中途补充中文", second.messages.last().content)
            assertEquals(second.messages.size, second.diagnosticSources.length())
            for (i in second.messages.indices) {
                val source = second.diagnosticSources.getJSONObject(i)
                assertEquals(i, source.getInt("messageIndex"))
                assertEquals(messageDigest(second.messages[i]), source.getString("revision"))
            }
            assertEquals(f.sessions.promptedId("steer-2"), second.diagnosticSources.getJSONObject(second.messages.lastIndex).getString("sourceId"))
            writeMetric("item5-native-steer", JSONObject().put("messages", second.messages.size)
                .put("historyQueries", telemetry.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }))
        }
    }

    @Test fun interruptedToolRecoveryRefetchesCommittedRowsAndPersistsPicturesWithoutReexecuting() {
        val telemetry = QueryTelemetry()
        Fixture(folder.newFolder("native-recovery"), telemetry).use { f ->
            f.listenerHistoryChecks = false
            val calls = JSONArray().put(JSONObject().put("id", "call-1").put("name", "write_file").put("arguments", "{}"))
                .put(JSONObject().put("id", "call-2").put("name", "write_file").put("arguments", "{\"x\":1}"))
            f.inbox.atomic {
                check(f.inbox.append(info.id, storedMessage("req-0", "user", "原始中文请求"), SessionBox.history))
                check(f.inbox.append(info.id, storedMessage("asst-0", "assistant", null, toolCalls = calls), SessionBox.history))
            }
            f.inbox.saveState(info.id, "tool-intent:call-2", JSONObject().put("executionId", "exec-2")
                .put("requestId", "req-2").toString())
            f.recovery = { intent ->
                if (intent.call.id == "call-2") HarnessToolResult("已恢复的工具结果", true,
                    pictures = listOf(ChatImage("图.png", "image/png", "YWJj"))) else null
            }
            telemetry.reset()
            f.send("继续中文处理", "recovery-turn")
            f.idle()
            assertEquals(0, f.toolCalls.get())
            assertTrue("tool.unconfirmed" in f.observed)
            assertTrue("tool.recovered" in f.observed)
            val input = f.inputs.last()
            val roles = input.messages.map { it.role }
            assertEquals(listOf(Role.SYSTEM, Role.USER, Role.ASSISTANT, Role.TOOL, Role.TOOL, Role.USER, Role.USER), roles)
            assertEquals("原始中文请求", input.messages[1].content)
            assertTrue(input.messages[3].content!!.contains("outcome is unknown"))
            assertEquals("已恢复的工具结果", input.messages[4].content)
            assertEquals(listOf("YWJj"), input.messages[4].images.map { it.base64 })
            assertTrue(input.messages[5].content!!.startsWith("［程序补充，不是用户说的话］"))
            assertEquals(listOf("YWJj"), input.messages[5].images.map { it.base64 })
            assertEquals("继续中文处理", input.messages[6].content)
            assertEquals(input.messages.size, input.diagnosticSources.length())
            for (i in input.messages.indices) {
                val source = input.diagnosticSources.getJSONObject(i)
                assertEquals(i, source.getInt("messageIndex"))
                assertEquals(messageDigest(input.messages[i]), source.getString("revision"))
            }
            val firstQueries = telemetry.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }
            telemetry.reset()
            f.send("下一轮不能重复恢复", "recovery-next")
            f.idle()
            assertEquals(0, f.toolCalls.get())
            val next = f.inputs.last()
            assertEquals(1, next.messages.count { it.role == Role.TOOL && it.content == "已恢复的工具结果" })
            assertEquals(1, next.messages.count { it.role == Role.TOOL && it.content!!.contains("outcome is unknown") })
            assertEquals(1, next.messages.count { it.role == Role.USER && it.content!!.startsWith("［程序补充") })
            for (i in next.messages.indices) {
                val source = next.diagnosticSources.getJSONObject(i)
                assertEquals(messageDigest(next.messages[i]), source.getString("revision"))
            }
            writeMetric("item5-native-recovery", JSONObject().put("firstHistoryQueries", firstQueries)
                .put("nextHistoryQueries", telemetry.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") })
                .put("messages", input.messages.size).put("nextMessages", next.messages.size))
            assertEquals(listOf(2, 1), listOf(firstQueries,
                telemetry.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }))
        }
    }

    @Test fun reopenedSessionRebuildsTheHistoryCacheAndKeepsChineseOrderAndSourceDigests() {
        val root = folder.newFolder("native-reopen")
        val before = QueryTelemetry()
        Fixture(root, before).use { f ->
            f.listenerHistoryChecks = false
            before.reset()
            f.send("重开前的中文请求🙂", "before-reopen")
            f.idle()
            writeMetric("item5-native-reopen-before", JSONObject().put("historyQueries",
                before.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }))
        }
        val after = QueryTelemetry()
        Fixture(root, after).use { f ->
            f.listenerHistoryChecks = false
            assertEquals(0, f.modelCalls.get())
            after.reset()
            f.action = { input, emit ->
                assertEquals(3, input.messages.size)
                assertEquals(Role.SYSTEM, input.messages[0].role)
                assertEquals("重开前的中文请求🙂", input.messages[1].content)
                assertEquals("Done", input.messages[2].content)
                assertEquals(input.messages.size, input.diagnosticSources.length())
                for (i in input.messages.indices) {
                    val source = input.diagnosticSources.getJSONObject(i)
                    assertEquals(i, source.getInt("messageIndex"))
                    assertEquals(messageDigest(input.messages[i]), source.getString("revision"))
                }
                reply(emit, "重开完成")
            }
            get(f.sessions.resume(info.id)); f.idle()
            assertTrue(f.errors.toString(), f.errors.isEmpty())
            val queries = after.statements.count { it.sql.contains("box='history'") && it.sql.contains("ORDER BY history_order") }
            writeMetric("item5-native-reopen-after", JSONObject().put("historyQueries", queries))
            assertEquals(1, queries)
        }
    }

    @Test fun modelLoopWritesActualFileAndPersistsToolAndFinalMessages() = Fixture().use { f ->
        f.action={input,emit->if(input.messages.none{it.role==Role.TOOL})calls(emit)else reply(emit,"Saved")}
        f.send();f.idle()
        assertEquals("write\n",File(f.root,"work.txt").readText());assertEquals(1,f.toolCalls.get())
        assertEquals("Saved",f.sessions.lastAssistantText(info.id));assertEquals(1,f.closes.get())
        val history=f.inbox.messages(info.id,SessionBox.history).map {it.message()}
        assertEquals(listOf("user","assistant","tool","assistant"),history.map {it.getString("role")})
        assertEquals("file committed",history[2].getString("content"));assertEquals("Saved",history.last().getString("content"))
        val intent=JSONObject(f.inbox.state(info.id,"tool-intent:write-1")!!)
        assertEquals("returned",intent.getString("phase"));assertTrue(intent.getString("executionId").isNotEmpty())
        record("normal",f.trace.toList())
    }
    @Test fun readAcknowledgementPrecedesAnyModelOutput() = Fixture().use { f ->
        val entered=CountDownLatch(1);val release=f.hold()
        f.action={_,emit->entered.countDown();check(release.await(5,TimeUnit.SECONDS));reply(emit)}
        f.send();assertTrue(entered.await(3,TimeUnit.SECONDS))
        assertEquals(listOf(listOf(f.sessions.promptedId("input"))),f.adopted.toList())
        assertEquals(1,f.inbox.messages(info.id,SessionBox.history).size);assertTrue(f.outputs.isEmpty())
        release.countDown();f.idle()
    }
    @Test fun steeringDuringAToolReachesTheNextStepWhileQueuedInputWaitsForAnotherTurn() = Fixture().use { f ->
        val entered=CountDownLatch(1);val release=f.hold()
        f.tool={File(f.root,"work.txt").appendText("write\n");entered.countDown();check(release.await(5,TimeUnit.SECONDS));HarnessToolResult("written",true)}
        f.action={input,emit->if(input.messages.none{it.role==Role.TOOL})calls(emit)else reply(emit)}
        f.send();assertTrue(entered.await(3,TimeUnit.SECONDS))
        f.send("new condition","steer",DeliveryMode.Steer)
        f.send("next request","queue",DeliveryMode.Queue)
        release.countDown()
        assertNotNull(f.outputs.poll(4,TimeUnit.SECONDS));assertNotNull(f.outputs.poll(4,TimeUnit.SECONDS));f.idle()
        assertEquals(3,f.inputs.size)
        assertTrue(f.inputs[1].messages.any {it.content=="new condition"})
        assertFalse(f.inputs[1].messages.any {it.content=="next request"})
        assertTrue(f.inputs[2].messages.any {it.content=="next request"});assertEquals(1,f.toolCalls.get())
    }
    @Test fun injectedNoticeIsSilentButAppearsInTheNextActualStep() = Fixture().use { f ->
        get(f.sessions.inject(info.id,"notice:settings:v1","Policy changed","settings"))
        f.idle();assertEquals(0,f.modelCalls.get())
        f.send();f.idle()
        assertTrue(f.inputs.single().messages.any {it.content=="Policy changed"})
        assertEquals("notice",f.inbox.messages(info.id,SessionBox.history).first().source().getString("form"))
    }
    @Test fun noticeInjectedDuringToolExecutionPreservesProviderToolResponseAdjacency() = Fixture().use { f ->
        val entered=CountDownLatch(1);val release=f.hold()
        f.tool={entered.countDown();check(release.await(5,TimeUnit.SECONDS));HarnessToolResult("actual result",true)}
        f.action={input,emit->
            if(input.messages.none {it.role==Role.TOOL})calls(emit)
            else {
                val index=input.messages.indexOfFirst {it.toolCalls.isNotEmpty()}
                assertEquals(Role.TOOL,input.messages[index+1].role)
                assertEquals("notice between dispatch and completion",input.messages[index+2].content)
                assertEquals(1,input.messages.count {it.content=="notice between dispatch and completion"})
                assertEquals(input.messages.size,input.diagnosticSources.length())
                for(i in input.messages.indices){
                    val actual=input.diagnosticSources.getJSONObject(i)
                    assertEquals(i,actual.getInt("messageIndex"))
                    assertEquals(DiagnosticMaterials.digest(input.messages[i].toJson().toString()),actual.getString("revision"))
                }
                assertEquals("notice",input.diagnosticSources.getJSONObject(index+2).getString("form"))
                assertEquals("dsh-superagent",input.diagnosticSources.getJSONObject(index+2).getString("source"))
                reply(emit)
            }
        }
        f.send();assertTrue(entered.await(3,TimeUnit.SECONDS))
        get(f.sessions.inject(info.id,"notice:concurrent","notice between dispatch and completion","concurrent notice"))
        release.countDown();f.idle()
        assertTrue(f.errors.toString(),f.errors.isEmpty());assertEquals("Done",f.sessions.lastAssistantText(info.id))
        val raw=f.inbox.messages(info.id,SessionBox.history).map {it.message()}
        val notice=raw.indexOfFirst {it.optString("content")=="notice between dispatch and completion"}
        val receipt=raw.indexOfFirst {it.optString("role")=="tool"}
        assertTrue(notice<receipt) // Persisted chronology was not rewritten.
    }
    @Test fun cancellationDoesNotClaimQuiescenceUntilTheModelActuallyReturnsAndCloses() = Fixture().use { f ->
        val entered=CountDownLatch(1);val cancelled=CountDownLatch(1);val release=f.hold()
        f.action={input,_->input.cancellation.onCancel {cancelled.countDown()}.use {
            entered.countDown();check(release.await(5,TimeUnit.SECONDS));input.cancellation.ensureActive()
        }}
        f.send();assertTrue(entered.await(3,TimeUnit.SECONDS))
        f.sessions.cancel(info.id,true);assertTrue(cancelled.await(2,TimeUnit.SECONDS))
        val idle=f.sessions.whenIdle(info.id).toCompletableFuture()
        assertThrows(TimeoutException::class.java) {idle.get(100,TimeUnit.MILLISECONDS)}
        assertTrue(f.sessions.running(info.id));assertEquals(0,f.closes.get())
        val trace=mutableListOf(edge("NS01","Running",JSONObject().put("modelEntered",entered.count==0L)),
            edge("NS06","Cancelling",JSONObject().put("cancelObserved",cancelled.count==0L).put("stillRunning",f.sessions.running(info.id))))
        release.countDown();get(idle);assertEquals(1,f.closes.get());assertFalse(f.sessions.running(info.id))
        assertTrue(f.outputs.isEmpty());assertTrue(f.errors.isEmpty())
        trace.add(edge("NS07","Idle",JSONObject().put("running",f.sessions.running(info.id)).put("modelCloses",f.closes.get())))
        record("cancel",trace)
    }
    @Test fun cancellationAfterFileCommitPreservesRealToolResultAndDoesNotRepeatItOnResume() = Fixture().use { f ->
        f.tool={signal->File(f.root,"work.txt").appendText("once\n");signal.cancel();HarnessToolResult("confirmed written",true)}
        f.action={_,emit->calls(emit)}
        f.send();f.idle();assertEquals(1,f.toolCalls.get())
        f.action={input,emit->assertTrue(input.messages.any{it.role==Role.TOOL && it.content=="confirmed written"});reply(emit,"Recovered")}
        get(f.sessions.resume(info.id));f.idle()
        assertEquals("once\n",File(f.root,"work.txt").readText());assertEquals(1,f.toolCalls.get())
        assertEquals("Recovered",f.sessions.lastAssistantText(info.id))
    }
    @Test fun missingToolReceiptIsMarkedUnknownAndIsNeverAutomaticallyReexecuted() = Fixture().use { f ->
        f.tool={File(f.root,"work.txt").appendText("uncertain\n");throw IllegalStateException("lost return")}
        f.action={_,emit->calls(emit)}
        f.send();f.idle();assertEquals("lost return",f.errors.poll(3,TimeUnit.SECONDS)?.message)
        f.action={input,emit->
            val prior=input.messages.single {it.role==Role.TOOL}
            assertTrue(prior.content!!.contains("outcome is unknown"));reply(emit,"Inspected")
        }
        get(f.sessions.resume(info.id));f.idle()
        assertEquals(1,f.toolCalls.get());assertEquals("uncertain\n",File(f.root,"work.txt").readText())
        assertTrue("tool.unconfirmed" in f.observed)
    }
    @Test fun independentlyCommittedToolReceiptCanBeRecoveredWithoutCallingTheToolAgain() = Fixture().use { f ->
        f.tool={File(f.root,"work.txt").writeText("committed externally");File(f.root,"tool-receipt.json").writeText("{\"result\":\"Original external receipt\"}");error("return interrupted")}
        f.action={_,emit->calls(emit)};f.send();f.idle()
        val original=JSONObject(f.inbox.state(info.id,"tool-intent:write-1")!!)
        f.recovery={intent->
            assertEquals(original.getString("executionId"),intent.executionId)
            assertEquals("committed externally",File(f.root,"work.txt").readText())
            HarnessToolResult(JSONObject(File(f.root,"tool-receipt.json").readText()).getString("result"),true)
        }
        f.action={input,emit->assertEquals("Original external receipt",input.messages.single {it.role==Role.TOOL}.content);reply(emit)}
        get(f.sessions.resume(info.id));f.idle()
        assertEquals(1,f.toolCalls.get());assertTrue("tool.recovered" in f.observed)
        assertEquals("recovered",JSONObject(f.inbox.state(info.id,"tool-intent:write-1")!!).getString("phase"))
    }
    @Test fun lostReceiptRetriesIdempotentToolsAndOnlyVerifiesNonIdempotentTools() {
        Fixture(folder.newFolder("receipt-recovered")).use { f ->
            f.listenerHistoryChecks = false
            val calls = JSONArray().put(JSONObject().put("id", "call-r").put("name", "write_file").put("arguments", "{}"))
            f.inbox.atomic {
                check(f.inbox.append(info.id, storedMessage("req-r", "user", "恢复回执"), SessionBox.history))
                check(f.inbox.append(info.id, storedMessage("asst-r", "assistant", null, toolCalls = calls), SessionBox.history))
            }
            f.inbox.saveState(info.id, "tool-intent:call-r", JSONObject().put("executionId", "exec-r")
                .put("requestId", "req-r").toString())
            f.recovery = { HarnessToolResult("原回执", true) }
            f.action = { input, emit ->
                assertTrue(input.messages.any { it.role == Role.TOOL && it.content == "原回执" })
                reply(emit, "Done")
            }
            f.send("继续", "recovered-turn"); f.idle()
            assertEquals(0, f.toolCalls.get())
            assertTrue("tool.recovered" in f.observed)
            println("MCP_CAP_TRACE receipt recovered R01=ReceiptFound R02=Confirmed")
        }
        Fixture(folder.newFolder("receipt-repeat")).use { f ->
            f.repeatableCall = { true }
            var attempts = 0
            f.tool = {
                attempts++
                File(f.root, "work.txt").appendText("attempt-$attempts\n")
                if (attempts == 1) throw IllegalStateException("lost return")
                HarnessToolResult("重试结果", true)
            }
            f.action = { _, emit -> calls(emit) }
            f.send("第一次", "repeat-first"); f.idle()
            assertEquals(1, f.toolCalls.get())
            f.action = { input, emit ->
                assertTrue(input.messages.any { it.role == Role.TOOL && it.content == "重试结果" })
                reply(emit, "Done")
            }
            get(f.sessions.resume(info.id)); f.idle()
            assertEquals(2, f.toolCalls.get())
            assertEquals("attempt-1\nattempt-2\n", File(f.root, "work.txt").readText())
            assertTrue("tool.retried" in f.observed)
            println("MCP_CAP_TRACE receipt repeatable R03=Missing R04=Retried R05=Confirmed")
        }
        Fixture(folder.newFolder("receipt-verify")).use { f ->
            f.tool = {
                File(f.root, "work.txt").appendText("once\n")
                throw IllegalStateException("lost return")
            }
            f.action = { _, emit -> calls(emit) }
            f.send("第一次", "verify-first"); f.idle()
            assertEquals(1, f.toolCalls.get())
            f.action = { input, emit ->
                val prior = input.messages.single { it.role == Role.TOOL }
                assertTrue(prior.content!!.contains("outcome is unknown"))
                assertTrue(prior.content!!.contains("read back actual state"))
                reply(emit, "Inspected")
            }
            get(f.sessions.resume(info.id)); f.idle()
            assertEquals(1, f.toolCalls.get())
            assertEquals("once\n", File(f.root, "work.txt").readText())
            assertTrue("tool.unconfirmed" in f.observed)
            println("MCP_CAP_TRACE receipt verify R03=Missing R06=Verify R07=Confirmed")
        }
    }

    @Test fun modelFailureKeepsAdoptedHistoryAndResumeDoesNotDuplicateInput() = Fixture().use { f ->
        f.action={_,_->throw IllegalStateException("provider disconnected")}
        f.send();f.idle();assertEquals(1,f.modelCalls.get());assertNotNull(f.errors.poll(2,TimeUnit.SECONDS))
        f.action={input,emit->assertEquals(1,input.messages.count {it.content=="Work"});reply(emit)}
        get(f.sessions.resume(info.id));f.idle()
        assertEquals(2,f.modelCalls.get());assertEquals(1,f.inbox.messages(info.id,SessionBox.history).count {it.message().optString("content")=="Work"})
        record("resume",f.trace.toList())
    }
    @Test fun reopenDoesNotRunUntilExplicitResumeAndUsesPersistedToolHistory() {
        val root=folder.newFolder()
        Fixture(root).use { f->f.action={input,emit->if(input.messages.none{it.role==Role.TOOL})calls(emit)else reply(emit)};f.send();f.idle() }
        Fixture(root).use { f->
            assertEquals(0,f.modelCalls.get());assertTrue(get(f.sessions.holds(info.id,"input")))
            f.action={input,emit->assertTrue(input.messages.any{it.role==Role.TOOL});reply(emit,"Read existing work")}
            get(f.sessions.resume(info.id));f.idle();assertEquals(0,f.toolCalls.get())
            assertEquals("write\n",File(root,"work.txt").readText())
        }
    }
    @Test fun unfinishedMasterTurnIsRecoverableAfterAdoptionAndProcessReopening() {
        for(cancelled in listOf(false,true)){
            val root=folder.newFolder();val master=info.copy(id="orchestrator",role=SessionRole.orchestrator)
            Fixture(root).use { f->
                get(f.sessions.ensure(master))
                if(cancelled){
                    val entered=CountDownLatch(1);val release=f.hold()
                    f.action={input,_->entered.countDown();check(release.await(5,TimeUnit.SECONDS));input.cancellation.ensureActive()}
                    f.send(id=master.id);assertTrue(entered.await(3,TimeUnit.SECONDS));f.sessions.cancel(master.id,true);release.countDown()
                }else{f.action={_,_->error("master inference failed")};f.send(id=master.id)}
                f.idle(master.id)
                assertTrue(f.inbox.messages(master.id,SessionBox.nextTurn).isEmpty())
                assertEquals(1,f.inbox.messages(master.id,SessionBox.history).size)
                assertTrue(f.sessions.needsResume(master.id))
            }
            Fixture(root).use { f->
                get(f.sessions.ensure(master));assertEquals(0,f.modelCalls.get())
                assertTrue(f.sessions.needsResume(master.id))
                f.action={input,emit->assertEquals(1,input.messages.count {it.content=="Work"});reply(emit,"Recovered master")}
                get(f.sessions.resume(master.id));f.idle(master.id)
                assertFalse(f.sessions.needsResume(master.id));assertEquals("Recovered master",f.sessions.lastAssistantText(master.id))
            }
        }
    }
    @Test fun completedMasterHistoryAndSilentNoticesDoNotRequestAutomaticResume() {
        val root=folder.newFolder();val master=info.copy(id="orchestrator",role=SessionRole.orchestrator)
        Fixture(root).use { f->
            get(f.sessions.ensure(master));f.send(id=master.id);f.idle(master.id)
            assertFalse(f.sessions.needsResume(master.id))
            get(f.sessions.inject(master.id,"notice:after-completion","Settings saved","settings"))
            assertFalse(f.sessions.needsResume(master.id));assertEquals(1,f.modelCalls.get())
        }
        Fixture(root).use { f->
            get(f.sessions.ensure(master));assertFalse(f.sessions.needsResume(master.id));assertEquals(0,f.modelCalls.get())
            assertTrue(f.inbox.messages(master.id,SessionBox.history).isNotEmpty())
        }
    }
    @Test fun differentSessionsCanActuallyRunSimultaneously() = Fixture().use { f ->
        val entered=CountDownLatch(2);val release=f.hold()
        f.action={_,emit->entered.countDown();check(release.await(5,TimeUnit.SECONDS));reply(emit)}
        val second=info.copy(id="worker-two",directory="/isolated/two")
        get(f.sessions.ensure(second));f.send();f.send(id=second.id)
        assertTrue(entered.await(3,TimeUnit.SECONDS));assertTrue(f.sessions.running(info.id));assertTrue(f.sessions.running(second.id))
        release.countDown();f.idle();f.idle(second.id);assertEquals(2,f.closes.get())
    }
    @Test fun incompleteModelToolOutputNeverExecutesTheTool() = Fixture().use { f ->
        f.action={_,emit->calls(emit,complete=false)}
        f.send();f.idle()
        assertEquals(0,f.toolCalls.get());assertFalse(File(f.root,"work.txt").exists())
        assertTrue(f.errors.poll(2,TimeUnit.SECONDS) is ModelFailure)
    }
    @Test fun opaqueModelContinuationAndImagesSurviveCancelledTurnAndReopen() {
        val root=folder.newFolder();val imported=AtomicReference<String>()
        fun model(script:(ModelInput,(ChatStreamEvent)->Unit)->Unit)=object:ModelSession {
            override val binding=ModelBinding("fixture","thinking","same")
            override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
            override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit)=script(input,emit)
            override fun importContinuation(value:ModelContinuation){imported.set(value.payload)}
            override fun exportContinuation()=ModelContinuation(binding,"opaque-private-state")
            override fun close(){}
        }
        Fixture(root).use { f ->
            f.factory={model {_,emit->calls(emit)}}
            f.tool={signal->signal.cancel();HarnessToolResult("image exists",true,pictures=listOf(ChatImage("diagram","image/png","YWJj")))}
            f.send();f.idle()
        }
        Fixture(root).use { f ->
            f.factory={model {input,emit->
                assertEquals("opaque-private-state",imported.get())
                assertEquals(listOf("YWJj"),input.messages.filter{it.role==Role.USER}.flatMap {it.images}.map {it.base64})
                reply(emit)
            }}
            get(f.sessions.resume(info.id));f.idle();assertTrue(f.errors.isEmpty());assertEquals(0,f.toolCalls.get())
        }
    }
    @Test fun actualDeepSeekAdapterStreamsThroughHttpModelLoopAndARealFileTool() = Fixture().use { f ->
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val requests=CopyOnWriteArrayList<JSONObject>()
        server.createContext("/chat/completions") { exchange ->
            val request=JSONObject(exchange.requestBody.bufferedReader().use {it.readText()});requests.add(request)
            val messages=request.getJSONArray("messages")
            val hasTool=(0 until messages.length()).any{messages.getJSONObject(it).optString("role")=="tool"}
            val delta=if(hasTool)JSONObject().put("content","File verified") else JSONObject().put("tool_calls",JSONArray().put(
                JSONObject().put("index",0).put("id","native-call").put("type","function").put("function",JSONObject().put("name","write_file").put("arguments","{}"))))
            val chunk=JSONObject().put("choices",JSONArray().put(JSONObject().put("index",0).put("delta",delta).put("finish_reason",if(hasTool)"stop" else "tool_calls")))
            val response=("data: $chunk\n\ndata: [DONE]\n\n").toByteArray()
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,response.size.toLong())
            exchange.responseBody.use {it.write(response)}
        }
        server.start()
        try {
            f.factory={CompletionsModelSession(ModelBinding("deepseek","fixture","local-only"),
                ModelHttp(baseUrl="http://127.0.0.1:${server.address.port}",optionalKey=true),"", capabilities = com.mindtravel.reduction.runtime.model.ModelCapabilities.host)}
            f.send();f.idle()
            assertTrue(f.errors.toString(),f.errors.isEmpty());assertEquals(2,requests.size)
            assertEquals("write\n",File(f.root,"work.txt").readText());assertEquals("File verified",f.sessions.lastAssistantText(info.id))
            assertEquals(1,f.toolCalls.get())
        } finally {server.stop(0)}
    }
    @Test fun hostEventIdempotencyDoesNotReuseAnotherProducersMessageId() = Fixture().use { f ->
        val message=SessionMessage("same-id",JSONObject().put("role","assistant").put("content","one"),JSONObject().put("kind","host"))
        assertTrue(f.inbox.appendOnce(info.id,"event-one",message));assertFalse(f.inbox.appendOnce(info.id,"event-one",message))
        assertTrue(f.inbox.appendOnce(info.id,"event-two",message))
        assertEquals(2,f.inbox.messages(info.id,SessionBox.history).size)
        assertThrows(IllegalStateException::class.java){f.inbox.atomic {f.inbox.appendOnce(info.id,"rolled-back",message);error("rollback")}}
        assertTrue(f.inbox.appendOnce(info.id,"rolled-back",message));assertEquals(3,f.inbox.messages(info.id,SessionBox.history).size)
    }
}

/** A real owned thread remains live when the model's close acknowledgement fails. */
internal class LiveModelCleanupProbe(name:String):ModelSession {
    override val binding=ModelBinding(name,"fixture",name)
    val allowClose=AtomicBoolean(false)
    val closeCalls=AtomicInteger()
    val streamCalls=AtomicInteger()
    val streamEntered=CountDownLatch(1)
    val inputSignal=AtomicReference<CancelSignal?>(null)
    @Volatile var streamRelease:CountDownLatch?=null
    private val release=CountDownLatch(1)
    private val entered=CountDownLatch(1)
    val resource=Thread({entered.countDown();release.await()},"owned-model-resource-$name").apply{isDaemon=true;start()}
    init { check(entered.await(5,TimeUnit.SECONDS)) }
    override fun negotiate(input:ModelInput)=ModelPlan(ToolEnforcement.AUTO)
    override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit) {
        streamCalls.incrementAndGet();inputSignal.set(input.cancellation);streamEntered.countDown()
        streamRelease?.await();input.cancellation.ensureActive()
        emit(ChatStreamEvent.Content("Finished"));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)
    }
    override fun importContinuation(value:ModelContinuation) {}
    override fun exportContinuation():ModelContinuation?=null
    override fun close() {
        if(!resource.isAlive)return
        closeCalls.incrementAndGet()
        if(!allowClose.get())throw ModelFailure(ModelFailureKind.CLEANUP_FAILED,"The owned model resource has not confirmed release")
        release.countDown();resource.join(5000)
        check(!resource.isAlive) { "Owned model resource is still alive" }
    }
    fun forceClose() { allowClose.set(true);close() }
}
