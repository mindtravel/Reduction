package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOffice

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun verifyChiefCancellationDiagnostics(temp: File) {
    val root=File(temp,"chief-cancellation-diagnostics").apply { mkdirs() }
    DiagnosticLog(File(root,"diagnostics"),"chief-cancellation-contract").use { log ->
        val store=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(File(root,"office"),diagnostics={log})
        fun submit(label:String):Pair<String,String> {
            val trace=UUID.randomUUID().toString()
            val ticket=store.submit(trace,label,JSONObject().put("project","fixture").put("root",root.canonicalPath)
                .put("goal",label).put("sources",JSONArray()))
            return ticket to trace
        }
        fun events(trace:String)=log.readTrace(trace).objects()
        fun data(event:JSONObject)=JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        fun cancellationEvents(trace:String)=events(trace).filter { it.getString("eventType").startsWith("cancellation.") }
        fun worker()=JSONObject().put("id","worker").put("status","running").put("attempts",1).put("actor","staff")
            .put("title","fixture worker").put("task","isolated diagnostic fixture").put("deps",JSONArray())

        val (queued,queuedTrace)=submit("cancel before claim")
        val initial=events(queuedTrace)
        check(initial.first().getString("eventType")=="trace.started")
        check(data(initial.first()).getString("profile")=="background_task")
        check(!data(initial.first()).getJSONObject("conditions").getBoolean("notificationExpected"))
        check(!initial.first().getJSONObject("businessRefs").getBoolean("originKnown"))
        check(!initial.first().getJSONObject("businessRefs").has("originMessageId"))
        val stopped=store.requestCancellation(queued) {}
        check(stopped.getBoolean("stopped") && stopped.getBoolean("effectKnown"))
        check(stopped.getJSONObject("evidence").getBoolean("notStarted"))
        check(store.claim("fixture")==null)
        val repeat=store.requestCancellation(queued) {}
        check(repeat.getString("requestId")==stopped.getString("requestId"))
        check(cancellationEvents(queuedTrace).size==2)
        val queuedReport=log.verifyTrace(queuedTrace,store::diagnosticEvidence)
        check(queuedReport.getBoolean("complete")) { queuedReport.toString(2) }

        val (racing,racingTrace)=submit("cancel between claim and owner registration")
        val claimed=requireNotNull(store.claim("fixture"));check(claimed.getString("id")==racing)
        val epoch=claimed.getInt("epoch")
        val released=CountDownLatch(1)
        val ready=CountDownLatch(1)
        val ranWork=AtomicBoolean(false)
        val signal=CancelSignal()
        val owner=CompletableFuture.supplyAsync {
            ready.countDown()
            check(released.await(10,TimeUnit.SECONDS))
            try {
                // Same live ledger gate used by ChiefOffice immediately after registering its owner.
                if(!store.isAttemptRunning(racing,epoch)) signal.cancel()
                signal.ensureActive()
                ranWork.set(true)
            } catch (_:java.util.concurrent.CancellationException) {
            } finally { store.executionReturned(racing,epoch) }
        }
        check(ready.await(10,TimeUnit.SECONDS))
        val pending=store.requestCancellation(racing) {}
        check(!pending.getBoolean("stopped") && !pending.has("observedAt"))
        check(cancellationEvents(racingTrace).size==1)
        check(!log.verifyTrace(racingTrace,store::diagnosticEvidence).getBoolean("complete"))
        released.countDown();owner.get(10,TimeUnit.SECONDS)
        check(!ranWork.get())
        val settled=store.detail(racing).getJSONObject("cancellation")
        check(settled.getBoolean("stopped") && settled.getBoolean("effectKnown"))
        val ended=events(racingTrace).single { it.getString("eventType")=="task.execution.returned" }
        val started=events(racingTrace).single { it.getString("eventType")=="task.started" }
        check(ended.getString("spanId")==started.getString("spanId"))
        check(settled.getString("targetSpanId")==started.getString("spanId"))
        check(log.verifyTrace(racingTrace,store::diagnosticEvidence).getBoolean("complete"))

        val (unknown,unknownTrace)=submit("cancel write with missing operation receipt")
        val active=requireNotNull(store.claim("fixture"))
        val unknownEpoch=active.getInt("epoch")
        store.update(unknown) { it.put("nodes",JSONArray().put(worker())) }
        val call=UUID.randomUUID().toString()
        store.startCall(call,unknown,"worker",unknownEpoch,1,WorkspaceActor.STAFF,"fixture_write","fingerprint","","write-"+call,true)
        // A real fixture side effect exists, but no business commit receipt has been supplied.
        File(root,"unconfirmed-write.txt").writeText("a write cannot be inferred safe merely from the caller returning")
        store.requestCancellation(unknown) {}
        val tool=log.span(unknownTrace,"tool.audit",JSONObject().put("ticket",unknown).put("epoch",unknownEpoch)
            .put("node","worker").put("callId",call).put("executionCallId",call).put("tool","fixture_write").put("operationId","write-"+call))
        store.finishCall(call,"failed","interrupted",JSONArray(),false,tool,"No operation receipt")
        val returned=store.executionReturned(unknown,unknownEpoch)
        check(returned.getBoolean("stopped") && !returned.getBoolean("effectKnown"))
        val unknownResult=store.detail(unknown).getJSONObject("cancellation")
        check(unknownResult.getBoolean("stopped") && !unknownResult.getBoolean("effectKnown"))
        check(unknownResult.getJSONObject("evidence").getJSONArray("unknownEffectCalls").toString().contains(call))
        check(!log.verifyTrace(unknownTrace,store::diagnosticEvidence).getBoolean("complete"))

        val (normalShell,normalTrace)=submit("ordinary executor return does not assert workload-tree cancellation")
        val normalEpoch=requireNotNull(store.claim("fixture")).getInt("epoch")
        store.update(normalShell) { it.put("nodes",JSONArray().put(worker())) }
        val normalCall=UUID.randomUUID().toString()
        val normalRefs=JSONObject().put("ticket",normalShell).put("epoch",normalEpoch).put("node","worker")
            .put("callId",normalCall).put("executionCallId",normalCall).put("operationId","normal-"+normalCall).put("tool","shell")
        val normalTool=log.span(normalTrace,"tool",normalRefs)
        val command=File(System.getProperty("java.home"),"bin/java").absolutePath
        val callStarted=System.nanoTime()
        val arguments=JSONObject().put("command",command+" -version").toString()
        normalTool.event("tool.requested",JSONObject().put("name","shell").put("arguments",arguments))
        for(scope in listOf("dispatch","target_effect")) normalTool.event("tool.authorization",JSONObject()
            .put("requestedArguments",arguments).put("effectiveArguments",arguments).put("allowed",true).put("scope",scope))
        store.startCall(normalCall,normalShell,"worker",normalEpoch,1,WorkspaceActor.STAFF,"shell","fingerprint","","normal-"+normalCall,true)
        normalTool.event("tool.executing",JSONObject().put("name","shell").put("arguments",arguments).put("declaration",
            JSONObject().put("type","function").put("function",JSONObject().put("name","shell").put("description","isolated executor fixture")
                .put("parameters",JSONObject().put("type","object").put("properties",JSONObject().put("command",JSONObject().put("type","string")))
                    .put("required",JSONArray().put("command"))))))
        val normalExecutor=normalTool.child("shell.process")
        normalExecutor.event("shell.launch.requested",JSONObject().put("command",command+" -version").put("cwd",root.absolutePath).put("timeoutSeconds",10))
        val normalProcess=ProcessBuilder(command,"-version").directory(root).redirectErrorStream(true).start()
        normalExecutor.event("shell.started",JSONObject().put("pid",normalProcess.pid()).put("scope","executor_process"))
        check(normalProcess.waitFor(10,TimeUnit.SECONDS))
        val output=normalProcess.inputStream.bufferedReader().use { it.readText() }
        val capture=normalExecutor.openTextCapture("executor-output")
        capture.append(output)
        normalExecutor.event("shell.exited",JSONObject().put("exitCode",normalProcess.exitValue()).put("timedOut",false)
            .put("pid",normalProcess.pid()).put("scope","executor_process").put("executorHost","contract_subprocess")
            .put("processStopped",true).put("outputReaderStopped",true).put("cancelRequested",false))
        normalExecutor.event("shell.output",JSONObject().put("evidence",capture.finish()).put("combinedStreams",true))
        normalTool.event("tool.raw_result",JSONObject().put("text",output).put("status","SUCCEEDED"))
        check(store.finishCall(normalCall,"ok",null,JSONArray(),true,normalTool,output))
        normalTool.event("tool.returned",JSONObject().put("text",output).put("status","SUCCEEDED").put("elapsedNs",System.nanoTime()-callStarted)
            .put("receipts",JSONArray()),"succeeded")
        store.update(normalShell) { it.getJSONArray("nodes").getJSONObject(0).put("status","done")
            it.put("status","done").put("phase","已交付").put("result","Observed normal executor return") }
        val normalReturn=store.executionReturned(normalShell,normalEpoch)
        check(normalReturn.getBoolean("localExecutionEnded") && normalReturn.getString("scope")=="local_task_owner")
        check(!normalReturn.getBoolean("stopped")) { "No workload-tree stop receipt was observed" }
        val normalEvent=events(normalTrace).single { it.getString("eventType")=="task.execution.returned" }
        check(normalEvent.getString("outcome")=="returned")
        val normalReport=log.verifyTrace(normalTrace,store::diagnosticEvidence)
        check(normalReport.getBoolean("complete")) { normalReport.toString(2) }

        val (shell,shellTrace)=submit("executor process exit is not a workload-tree stop receipt")
        val shellEpoch=requireNotNull(store.claim("fixture")).getInt("epoch")
        store.update(shell) { it.put("nodes",JSONArray().put(worker())) }
        val shellCall=UUID.randomUUID().toString()
        store.startCall(shellCall,shell,"worker",shellEpoch,1,WorkspaceActor.STAFF,"shell","fingerprint","","shell-"+shellCall,true)
        val refs=JSONObject().put("ticket",shell).put("epoch",shellEpoch).put("node","worker")
            .put("callId",shellCall).put("executionCallId",shellCall).put("operationId","shell-"+shellCall).put("tool","shell")
        val shellContext=log.span(shellTrace,"shell.process",refs)
        val java=File(System.getProperty("java.home"),"bin/java").absolutePath
        shellContext.event("shell.launch.requested",JSONObject().put("command",java+" -version").put("cwd",root.absolutePath).put("timeoutSeconds",10))
        val process=ProcessBuilder(java,"-version").directory(root).redirectErrorStream(true).start()
        shellContext.event("shell.started",JSONObject().put("command",java+" -version").put("cwd",root.absolutePath)
            .put("timeoutSeconds",10).put("pid",process.pid()).put("scope","executor_process")
            .put("executorHost","contract_subprocess"))
        store.requestCancellation(shell) {}
        check(process.waitFor(10,TimeUnit.SECONDS))
        process.inputStream.use { it.readBytes() }
        shellContext.event("shell.exited",JSONObject().put("exitCode",process.exitValue()).put("timedOut",false)
            .put("pid",process.pid()).put("scope","executor_process").put("executorHost","contract_subprocess")
            .put("processStopped",!process.isAlive).put("outputReaderStopped",true).put("cancelRequested",true))
        store.finishCall(shellCall,"cancelled","cancelled",JSONArray(),false,shellContext,"Local executor receipt only")
        val shellResult=store.executionReturned(shell,shellEpoch)
        check(!shellResult.getBoolean("stopped"))
        check(shellResult.getJSONObject("evidence").getBoolean("localExecutorStopped"))
        check(!shellResult.getJSONObject("evidence").getBoolean("workloadStopObserved"))
        check(!store.detail(shell).getJSONObject("cancellation").getBoolean("stopped"))
        check(!log.verifyTrace(shellTrace,store::diagnosticEvidence).getBoolean("complete"))

        val origin=UUID.randomUUID().toString()
        val conversation=log.span(origin,"conversation",JSONObject().put("conversationId",UUID.randomUUID().toString()).put("originMessageId",origin).put("notificationSource","desktop"))
        conversation.event("trace.started",JSONObject().put("profile","text_chat").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false).put("modelExpected",false)))
        val inherited=store.submit(origin,"existing conversation",JSONObject().put("project","fixture").put("root",root.canonicalPath)
            .put("goal","existing conversation").put("sources",JSONArray()),ChiefNotificationTarget("desktop","turn",origin,1))
        check(events(origin).count { it.getString("eventType")=="trace.started" }==1)
        store.requestCancellation(inherited) {}
        check(events(origin).count { it.getString("eventType")=="trace.started" }==1)
        println("PASS independent Chief profiles, cancellation request/actual return, owner-registration race, unknown effects and executor-only scope")
    }
}
