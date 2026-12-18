package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.storage.QueryTelemetry
import com.mindtravel.reduction.runtime.api.storage.writeMetric
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture

import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceRepository
import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceToolFactory
import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceCommandRunner
import com.mindtravel.reduction.app.desktopsuperagent.host.WorkspaceChatAttachments

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.runtime.platform.shellPath

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant

import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.AttachmentId


import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import java.nio.file.Path

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles

import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaces
import com.mindtravel.reduction.app.desktopsuperagent.superagent.BoundWorkspaceHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopSuperAgentWorkspaceHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostAuthority
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostDiagnostics
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostExecution
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostSessions
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostStorage
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceHostTools
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceCommandRequest

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceStateLease
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.environmentLines
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Attention
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Report
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketEnd
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketInput
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.EvalConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceEnvironment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.VariableSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real PersonalStore, runtime SQLite, native card/file tools and model request bridge. */
class DesktopSuperAgentWorkspaceHostTest {
    @get:Rule val folder=TemporaryFolder()
    private companion object {
        const val REQUEST_BRIEF = "把这次对话里用户要的原始报告完整复制到工作区，并核对原文没有改动。"
    }
    private fun shellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private val emptyTools=object:HarnessTools {
        override fun declarations()=emptyList<ToolSpec>()
        override fun execute(call:ToolCall,executionId:String,requestId:String)=error("No fixture core tool")
    }
    private class AcceptRoute(private val triggerId: String) : HarnessTools {
        override fun declarations() = listOf(ToolSpec("orchestrator_route", "Accept a trigger", emptyList()))
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult =
            HarnessToolResult(JSONObject().put("results", JSONArray().put(JSONObject()
                .put("trigger_id", triggerId).put("kind", "accept").put("decision", "accept")
                .put("ticket", JSONObject().put("ticket_id", "ticket")))).toString(), true)
    }
    private inner class Fixture(val name:String="one", val beta:Boolean=false, val userWritable:Boolean=true):AutoCloseable {
        val root=folder.newFolder(name)
        val state=File(root,if(beta)"native-runtime" else "state").apply{mkdirs()}
        val bound=(if(beta)File(state,"superagent-beta/workspace") else File(root,"workspace")).apply{mkdirs()}
        val workspace=(if(beta)File(root,"user") else bound).apply{mkdirs()}
        val source=PersonalStore(JdbcLedger(File(state,"personal.sqlite3")))
        val cards=CardRepository(source,File(state,"cache"))
        val io=Executors.newCachedThreadPool()
        val log=DiagnosticLog(File(state,"diagnostics"),"host-test",freeSpace={Long.MAX_VALUE})
        var workspaceRef=AssistantWorkspaceRef(if(beta)"beta" else name,"binding-1")
        var ticketWorkspaceNames: List<String> = if(beta)listOf("demo") else emptyList()
        var authorized=true
        var forged=false
        val model=RoleModelProfile("deepseek",mapOf("deepseek" to ModelApi("https://fixture.invalid/v1","orchestrator-model","orchestrator-secret")))
        val worker=RoleModelProfile("deepseek",mapOf("deepseek" to ModelApi("https://worker.invalid/v1","worker-model","worker-secret")))
        var settings=AppSettings(agentDirectories=if(beta)listOf(
            AgentDirectory(bound.path, WorkspacePermission.WRITE,projectId="beta"),
            AgentDirectory(workspace.path,if(userWritable)WorkspacePermission.WRITE else WorkspacePermission.READ,projectId="demo")) else
            listOf(AgentDirectory(bound.path, WorkspacePermission.WRITE,projectId="personal")),
            roleModels=RoleModels(model,model,worker))
        var grant=if(beta)WorkspaceGrant(card=setOf("read","edit","deliver")) else WorkspaceGrant(personal=true,card=setOf("read","edit","deliver"))
        var initial=SuperAgentSettings(paused=true,policy=PolicyConfig(sources=mapOf("assistant" to SourcePolicy(allowed=listOf(AllowedSender("person"))))))
        val requests=CopyOnWriteArrayList<ChatRequest>()
        val observed=CopyOnWriteArrayList<String>()
        val modelEntered=CountDownLatch(1)
        @Volatile var modelRelease:CountDownLatch?=null
        @Volatile var modelFailure:Throwable?=null
        var ambientEnvironment:Map<String,String> = emptyMap()
        var authorizeCommand:((WorkspaceRuntime,WorkspaceCommandRequest)->WorkspaceCommandAccess)?=null
        var rolePrompt:(WorkspaceRuntime,SessionInfo)->String = {_,_->"Fixture role instruction"}
        var modelGateway: ChatGateway? = null
        var enableJobs = false
        var enableSubagents = false
        var attachmentCapture: WorkspaceAttachmentCapture? = null
        var orchestrationTool: HarnessTools = emptyTools
        lateinit var openedHost: DesktopSuperAgentWorkspaceHost
        val reference=AssistantMessageRef(source.libraryId.value,DesktopSuperAgentWorkspaceHost.CONVERSATION,"user-message")
        init { source.transaction { put(PersonalMessage(MessageId(reference.messageId),"user","Research original",123456)) } }
        val trusted=object:AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace:AssistantWorkspaceRef,reference:AssistantMessageRef,accept:(PersistedAssistantMessage)->T):T {
                check(authorized && workspace==workspaceRef)
                val saved=source.transaction { requireNotNull(message(MessageId(reference.messageId))) }
                return accept(PersistedAssistantMessage(reference,AssistantMessageRole.USER,"person",saved.at,
                    if(forged)"fabricated" else saved.content,saved.attachments.map{AssistantOriginal(it.id.value,it.filename,it.mediaType,it.content.value)}))
            }
        }
        fun host():DesktopSuperAgentWorkspaceHost {
            val project=if(beta)"beta" else "personal"
            val binding=DesktopWorkspaceBinding(project,workspaceRef,bound,source.libraryId.value)
            val platform = DesktopRuntime.company
            val sources = CardSources(File(state, "mounts.json"))
            val roots:()->List<Pair<Path,Boolean>> = { WorkspaceAccess.readAll(settings, { File(it) }).map { Path.of(it.root) to it.writable } }
            val repository = DesktopWorkspaceRepository(platform, project, bound, { settings }, { grant }, cards, sources, listOf(state),
                roots = roots)
            val factory = workspaceToolFactory(platform, { settings }, cards, CardFiles(platform, cards, File(state, "exports")), sources,
                roots = roots) { _, _, _ -> }
            return DesktopSuperAgentWorkspaceHost(
                binding = binding,
                authority = WorkspaceHostAuthority(
                    settings = { settings },
                    grants = { grant },
                    checkCurrent = { saved -> check(authorized && saved.workspace == workspaceRef) },
                    ticketGrant = null,
                    ticketWorkspaces = { ticketWorkspaceNames },
                ),
                sessions = WorkspaceHostSessions(
                    gateway = modelGateway ?: object:TestChatGateway() { override fun stream(request:ChatRequest,onEvent:(ChatStreamEvent)->Unit) {
                        requests+=request;modelEntered.countDown()
                        modelRelease?.let{check(it.await(10,TimeUnit.SECONDS)) { "Fixture model was not released" }}
                        request.cancellation.ensureActive()
                        modelFailure?.let{throw it}
                        onEvent(ChatStreamEvent.Content("Acknowledged"));onEvent(ChatStreamEvent.Finished("stop"));onEvent(ChatStreamEvent.Done)
                    } },
                    ingress = trusted,
                    attachments = attachmentCapture ?: WorkspaceChatAttachments(source),
                    onOpen = {},
                    prompt = { runtime, info -> rolePrompt(runtime, info) },
                ),
                storage = WorkspaceHostStorage(
                    originals = source,
                    repository = repository,
                    toolFactory = factory,
                    cardId = { null },
                    cardLibrary = cards,
                ),
                diagnostics = WorkspaceHostDiagnostics(
                    span = { info -> log.span("trace-"+info.id,"workspace.model",JSONObject().put("workspace",name)) },
                    observation = { _, type, _ -> observed += type },
                    hostCause = {},
                    hostNotice = {},
                ),
                execution = WorkspaceHostExecution(
                    platform = platform,
                    commandRunner = workspaceCommandRunner(platform),
                    protectedRoots = listOf(state),
                    commandAccess = { runtime, request ->
                        requireNotNull(authorizeCommand) { "No command authorized in this fixture" }.invoke(runtime, request)
                    },
                    io = io,
                    workerEnvironment = ambientEnvironment,
                    jobs = null,
                    children = null,
                    enableShellJobs = enableJobs,
                    enableSubagents = enableSubagents,
                ),
                tools = WorkspaceHostTools(
                    orchestration = { _, _, _, _ -> orchestrationTool },
                ),
            )
        }
        val directoryFor: (String)->File = if(beta) { { File(state,"superagent-beta") } } else { { id -> File(File(state,"superagent-workspaces"),id) } }
        var databaseWrapper: ((SqliteDatabase)->SqliteDatabase)? = null
        private fun hostForManager(): BoundWorkspaceHost {
            val built = host().also { openedHost = it }
            val wrap = databaseWrapper ?: return built
            return object : BoundWorkspaceHost by built {
                override fun openDatabase(file: File) = wrap(built.openDatabase(file))
            }
        }
        val manager=DesktopWorkspaces(state,{hostForManager()},{initial},io,directoryFor)
        fun open()=manager.runtime(workspaceRef).get(10,TimeUnit.SECONDS)
        fun submit(runtime:WorkspaceRuntime,reference:AssistantMessageRef=this.reference,brief:String=REQUEST_BRIEF)=
            runtime.receiveFromSource { receive ->
                AssistantIngress(runtime.config.workspace,openedHost.assistantIngress,receive).submit(reference,brief)
            }.get(5,TimeUnit.SECONDS)
        fun main(runtime:WorkspaceRuntime)=SessionInfo(runtime.masterId,runtime.config.stateDirectory.path,"main",SessionRole.orchestrator)
        fun worker(runtime:WorkspaceRuntime):SessionInfo {
            val execution=File(runtime.config.stateDirectory,"work/sample").apply{mkdirs()}
            val at="2026-12-01T00:00:00.000Z"
            val ticket=Ticket("ticket","Sample","decision",Mandate("explicit","version",emptyMap(),ActorRef("assistant","person"),"scope"),
                mutableListOf(),mutableListOf(Assignment("assignment","running",at)),mutableListOf(),mutableListOf(),at,at,
                Origin("source",listOf("source")),execution=Execution("sample",execution.path,""))
            runtime.command{runtime.store.tickets.save(ticket)}.get(5,TimeUnit.SECONDS)
            return SessionInfo("worker-ticket",execution.path,"Sample",SessionRole.worker)
        }
        override fun close() { manager.shutdown().get(10,TimeUnit.SECONDS);io.shutdownNow();assertTrue(io.awaitTermination(5,TimeUnit.SECONDS)) }
    }

    @Test fun backgroundFinanceReportReachesAnIsolatedCard() = Fixture().use { h ->
        h.enableJobs = true
        val runtime = h.open()
        val info = h.worker(runtime)
        val tools = h.openedHost.modelHost(runtime).tools(info, CancelSignal())
        fun call(id: String, name: String, args: JSONObject): String {
            val result = tools.execute(ToolCall(id, name, args.toString()), id, "finance-test")
            assertTrue(result.text, result.succeeded)
            return result.text
        }
        val script = """printf '%s\n' 50000 -12500 -2300 > ledger
            |total=0
            |while read amount; do total=$((total + amount)); done < ledger
            |printf 'balance=%s' "${'$'}total" > report
            |cat report""".trimMargin()
        val job = JSONObject(call("finance", "shell", JSONObject().put("command", script).put("run_in_background", true)))
        val view = JSONObject(call("collect", "job_output", JSONObject().put("job_id", job.getString("job_id")).put("wait", true)))
        assertEquals(view.toString(), "completed", view.getString("status"))
        val result = view.getJSONObject("result")
        assertEquals(0, result.getInt("exit"))
        val report = result.getString("output")
        assertEquals("balance=35200", report)
        assertEquals(report, File(info.directory, "report").readText())
        val card = "Finance/Report"
        call("save-report", "card", JSONObject().put("card", card).put("do", JSONObject().put("create", "<p>$report</p>")))
        assertTrue(h.cards.document(card)!!.contains(report))
    }

    @Test fun nativeShellJobRejectsOtherOwnersAndStopsItsLinuxProcessTree() = Fixture().use { h ->
        h.enableJobs=true
        val runtime=h.open()
        val info=h.worker(runtime)
        val modelHost=h.openedHost.modelHost(runtime)
        val worker=modelHost.tools(info,CancelSignal())
        val main=modelHost.tools(h.main(runtime),CancelSignal())
        fun call(tools:HarnessTools,id:String,name:String,args:JSONObject=JSONObject()):HarnessToolResult =
            tools.execute(ToolCall(id,name,args.toString()),id,"native-jobs-test")
        val foreground=call(worker,"short","shell",JSONObject().put("command","printf short"))
        assertTrue(foreground.text,foreground.succeeded)
        assertEquals("short",JSONObject(foreground.text).getString("output"))
        val latePath=File(info.directory,"late").path
        val startedPath=File(info.directory,"started").path
        val started=call(worker,"background","shell",JSONObject().put("run_in_background",true)
            .put("command","printf before-stop; /bin/bash -c '/bin/sleep 31337; printf late > "+latePath+"' & printf ready > "+startedPath+"; wait"))
        assertTrue(started.text,started.succeeded)
        val jobId=JSONObject(started.text).getString("job_id")
        val marker=File(info.directory,"started")
        val till=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
        while(!marker.exists() && System.nanoTime()<till) java.lang.Thread.sleep(20)
        assertEquals("ready",marker.readText())
        val id=JSONObject().put("job_id",jobId)
        assertEquals(0,JSONObject(call(main,"list","job_list").text).getJSONArray("jobs").length())
        assertEquals("permission",call(main,"foreign-read","job_output",id).errorCode)
        assertEquals("permission",call(main,"foreign-kill","job_kill",id).errorCode)
        assertEquals("running",JSONObject(call(worker,"owner-read","job_output",id).text).getString("status"))
        val requested=call(worker,"owner-kill","job_kill",id)
        assertTrue(requested.text,requested.succeeded)
        val ended=call(worker,"owner-await","job_output",id.put("wait",true))
        assertTrue(ended.text,ended.succeeded)
        val view=JSONObject(ended.text)
        assertEquals("cancelled",view.getString("status"))
        assertEquals("before-stop",view.getJSONObject("result").getString("output"))
        assertFalse(File(info.directory,"late").exists())
        fun liveTree()=ProcessHandle.allProcesses().anyMatch{it.info().commandLine().map{line->line.contains("31337")}.orElse(false)}
        val gone=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while(liveTree() && System.nanoTime()<gone) java.lang.Thread.sleep(25)
        assertFalse("the stopped shell job process is still alive",liveTree())
        val events=h.log.readTrace("trace-"+info.id)
        val rows=(0 until events.length()).map(events::getJSONObject).filter { it.getJSONObject("businessRefs").optString("jobId")==jobId }
        val exits=(0 until events.length()).map(events::getJSONObject)
            .filter{it.optString("eventType")=="shell.exited"}
            .map{JSONObject(h.log.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8))}
        val exit=exits.lastOrNull{it.optBoolean("cancelRequested")}
        assertTrue("SJ06/SJ07: the stopped job has no cancelled exit evidence",exit!=null)
        assertTrue(requireNotNull(exit).getBoolean("processTreeExited"))
    }

    /** A task command has no runtime limit: the model's wait expiry moves it to background, not stops it. */
    @Test fun shellForegroundWaitExpiryLeavesTheCommandRunningInBackground() {
        Fixture().use { h ->
            h.enableJobs=true
            val runtime=h.open();val info=h.worker(runtime)
            val tools=h.openedHost.modelHost(runtime).tools(info,CancelSignal())
            val result=tools.execute(ToolCall("wait-expiry","shell",JSONObject().put("command","printf before; sleep 2; printf after")
                .put("timeoutSeconds",1).toString()),"wait-expiry","request")
            assertTrue(result.text,result.succeeded)
            val running=JSONObject(result.text)
            assertEquals("running",running.getString("status"))
            val id=running.getString("job_id")
            val done=tools.execute(ToolCall("wait-done","job_output",JSONObject().put("job_id",id).put("wait",true).toString()),
                "wait-done","request")
            assertTrue(done.text,done.succeeded)
            val view=JSONObject(done.text)
            assertEquals("completed",view.getString("status"))
            assertEquals("beforeafter",view.getJSONObject("result").getString("output"))
        }
    }

    @Test fun betaProfileRunsOneReadOnlyMasterAndAReadWriteWorkerInItsOwnStateDirectory() = Fixture("beta-boot", beta = true).use { h ->
        // The old harness's data directory must stay untouched by beta, including after a restart.
        val legacyDirectory = File(h.state, "superagent-workspaces/legacy/orchestrator.sqlite")
            .apply { parentFile.mkdirs(); writeText("legacy-tickets") }
        val legacyQuestions = File(h.state, "assistant-questions.sqlite3").apply { writeText("legacy-questions") }
        val runtime = h.open()
        assertEquals("one runtime state directory", File(h.state, "superagent-beta").canonicalFile,
            runtime.config.stateDirectory.canonicalFile)
        assertEquals("beta did not read or rewrite the old ticket directory", "legacy-tickets", legacyDirectory.readText())
        assertEquals("beta did not read or rewrite the old question store", "legacy-questions", legacyQuestions.readText())
        assertSame("opening the same binding reuses the one runtime", runtime, h.open())
        assertTrue("the master session exists", runtime.sessions.exists(runtime.masterId))
        runtime.sessions.prompt(runtime.masterId, "beta-boot", "Read the tools you were granted", DeliveryMode.Queue)
            .get(5, TimeUnit.SECONDS)
        runtime.sessions.whenIdle(runtime.masterId).get(5, TimeUnit.SECONDS)
        val main = h.main(runtime)
        val mainCard = h.openedHost.modelHost(runtime).tools(main, CancelSignal())
            .declarations().single { it.name == "card" }
        assertTrue("the main session has the card tool read-only: " + mainCard.description,
            mainCard.description.contains("\"card\":[\"read\"]"))
        val worker = h.worker(runtime)
        runtime.sessions.ensure(worker).get(5, TimeUnit.SECONDS)
        assertTrue("the worker session was created", runtime.sessions.exists(worker.id))
        val workerCard = h.openedHost.modelHost(runtime).tools(worker, CancelSignal())
            .declarations().single { it.name == "card" }
        assertTrue("the worker may edit cards: " + workerCard.description, workerCard.description.contains("\"edit\""))
        assertTrue("the worker may deliver cards: " + workerCard.description, workerCard.description.contains("\"deliver\""))
    }

    @Test fun refreshOfAnAlreadyRetiredBindingDoesNotStopItsReplacement() = Fixture().use { h ->
        val first=h.open()
        val retired=h.openedHost.binding
        h.workspaceRef=AssistantWorkspaceRef(h.name,"binding-replacement")
        val replacement=h.open()
        assertNotSame(first,replacement)
        assertThrows(IllegalArgumentException::class.java) { h.manager.stop(retired) }
        h.manager.stopIfOwned(retired).get(5,TimeUnit.SECONDS)
        assertSame(replacement,h.open())
        replacement.command { Unit }.get(5,TimeUnit.SECONDS)
        Unit
    }

    @Test fun managerKeepsOldLibrariesAndReusesOnlyTheExactBinding() {
        Fixture().use { h->
            val legacy=File(h.state,"workspace-chiefs.sqlite").apply{writeBytes(byteArrayOf(1,2,3,4))}
            val first=h.open();assertSame(first,h.open())
            assertEquals("superagent-workspaces",first.config.stateDirectory.parentFile.name)
            h.workspaceRef=h.workspaceRef.copy(bindingId="binding-2")
            val second=h.open();assertNotSame(first,second);assertNotEquals(first.config.stateDirectory,second.config.stateDirectory)
            WorkspaceStateLease.acquire(first.config.stateDirectory).use{it.requireHeld()}
            assertArrayEquals(byteArrayOf(1,2,3,4),legacy.readBytes())
            trace("bindings",listOf("DH01" to "Opening","DH02" to "Ready","DH04" to "Ready","DH05" to "Stopping","DH06" to "Closed"),JSONObject().put("first",first.config.stateDirectory.path)
                .put("second",second.config.stateDirectory.path).put("legacy",legacy.readBytes().toList()))
        }
    }
    @Test fun forgedSourceWrongLibraryAndRevokedMountNeverEnterRuntime() {
        Fixture().use { h->
            val runtime=h.open();h.forged=true
            assertThrows(ExecutionException::class.java){h.submit(runtime)}
            h.forged=false
            assertThrows(ExecutionException::class.java){h.submit(runtime,h.reference.copy(libraryId="another-library"))}
            h.authorized=false
            assertThrows(ExecutionException::class.java){h.submit(runtime)}
            assertTrue(runtime.store.read.recentTriggers().isEmpty())
            trace("refused",listOf("DH09" to "Refused"),JSONObject().put("triggerCount",runtime.store.read.recentTriggers().size))
            trace("revoked",listOf("DH01" to "Opening","DH02" to "Ready","DH07" to "Ready"),JSONObject().put("triggerCount",runtime.store.read.recentTriggers().size))
        }
    }
    @Test fun invalidInitialModelClosesTheRuntimeBeforeReleasingItsLease() {
        Fixture().use { h->
            h.initial=h.initial.copy(eval=EvalConfig(model=RoleModel("missing-provider","missing-model")))
            assertThrows(ExecutionException::class.java){h.open()}
            h.manager.stop(h.workspaceRef).get(10,TimeUnit.SECONDS)
            val directory=File(File(h.state,"superagent-workspaces"),DesktopWorkspaces.identity(h.host().binding))
            WorkspaceStateLease.acquire(directory).use{it.requireHeld()}
            trace("initialization-failed",listOf("DH01" to "Opening","DH03" to "Closed"),JSONObject().put("leaseReacquired",true).put("modelRequests",h.requests.size))
        }
    }
    @Test fun modelUsesActualRoleSettingsAndPreservesDiagnosticContextOnRequests() {
        Fixture().use { h->
            val runtime=h.open();val host=h.host();val bridge=host.modelHost(runtime)
            bridge.openModel(h.main(runtime)).use { it.stream(ModelInput(listOf(ChatMessage(Role.USER,"test")),emptyList())){} }
            bridge.openModel(h.worker(runtime)).use { it.stream(ModelInput(listOf(ChatMessage(Role.USER,"test")),emptyList())){} }
            assertEquals(listOf("orchestrator-model","worker-model"),h.requests.map{it.model})
            assertEquals(listOf("orchestrator-secret","worker-secret"),h.requests.map{it.apiKey})
            assertEquals(listOf("https://fixture.invalid/v1","https://worker.invalid/v1"),h.requests.map{it.apiBase})
            assertTrue(h.requests.all{it.diagnostic!=null})
        }
    }
    @Test fun coreModelOverrideKeepsProviderSpecificCredentialsAndOptions() {
        Fixture().use { h->
            h.initial=h.initial.copy(eval=EvalConfig(model=RoleModel("deepseek","override-model","high")))
            val runtime=h.open();val bridge=h.host().modelHost(runtime)
            bridge.openModel(h.main(runtime)).use { it.stream(ModelInput(emptyList(),emptyList())){} }
            assertEquals("override-model",h.requests.single().model)
            assertEquals("orchestrator-secret",h.requests.single().apiKey)
            assertEquals("high",h.requests.single().pluginOptions.fieldsFor("deepseek").getString("reasoning_effort"))
            runtime.command{runtime.store.saveSettings(h.initial.copy(eval=EvalConfig(model=RoleModel("not-installed","wrong"))))}.get(5,TimeUnit.SECONDS)
            assertThrows(RuntimeException::class.java){bridge.openModel(h.main(runtime))}
            assertEquals(1,h.requests.size)
        }
    }
    @Test fun actualCardResultIsIndependentlyDurableAndRecoveredWithoutReexecution() {
        Fixture().use { h->
            val runtime=h.open();h.submit(runtime)
            val info=h.worker(runtime);val bridge=h.host().modelHost(runtime)
            val call=ToolCall("create-card","card",JSONObject().put("card","Research/Result").put("do",JSONObject().put("create","<p>Actual card</p>")).toString())
            val result=bridge.tools(info,CancelSignal()).execute(call,"execution-1","request-1")
            assertTrue(result.text,result.succeeded)
            assertTrue(h.cards.document("Research/Result")!!.contains("Actual card"))
            val persisted=runtime.store.get("native-tool-receipt:execution-1") as JSONObject
            assertEquals(1,persisted.getJSONArray("snapshots").length())
            assertEquals(result,bridge.recoverToolResult(info,SessionToolIntent("execution-1","request-1",call)))
            assertThrows(IllegalArgumentException::class.java){bridge.recoverToolResult(info,SessionToolIntent("execution-1","request-1",call.copy(arguments="{}")))}
            h.manager.stop(h.workspaceRef).get(10,TimeUnit.SECONDS)
            val reopened=h.open();val recovery=h.host().modelHost(reopened)
            assertEquals(result,recovery.recoverToolResult(info,SessionToolIntent("execution-1","request-1",call)))
            assertEquals(1,h.source.transaction{cards().count{it.title=="Result"}})
            trace("receipt",listOf("DH08" to "Received","DH10" to "Returned","DH11" to "Returned","DH12" to "Refused"),JSONObject().put("receipt",persisted).put("readBack",h.cards.document("Research/Result")))
        }
    }
    @Test fun picturesAndAttachmentOriginalsSurviveToolReceiptRecovery() {
        Fixture().use { h->
            val bytes="Original attachment bytes".toByteArray()
            h.source.transaction {
                val digest=putBlob(bytes.inputStream())
                put(PersonalMessage(MessageId(h.reference.messageId),"user","Research original",123456,
                    listOf(AttachmentRef(AttachmentId("attachment"),"source.txt","text/plain",digest))))
            }
            val papers=File(h.root,"papers").apply{mkdirs()}
            h.settings=h.settings.copy(agentDirectories=h.settings.agentDirectories+
                AgentDirectory(papers.path, WorkspacePermission.WRITE,projectId="papers"))
            val runtime=h.open();h.submit(runtime)
            val paper=File(papers,"paper.pdf")
            org.apache.pdfbox.pdmodel.PDDocument().use { doc->doc.addPage(org.apache.pdfbox.pdmodel.PDPage());doc.save(paper) }
            val info=h.main(runtime);val bridge=h.host().modelHost(runtime)
            val call=ToolCall("pdf","read","{\"ref\":\"workspace/source/path/papers/paper.pdf\",\"page\":1}")
            val result=bridge.tools(info,CancelSignal()).execute(call,"pdf-execution","pdf-request")
            assertTrue(result.text,result.succeeded);assertEquals(1,result.pictures.size)
            assertEquals(result.pictures,bridge.recoverToolResult(info,SessionToolIntent("pdf-execution","pdf-request",call))!!.pictures)
            assertTrue(File(runtime.config.stateDirectory,"originals").walkTopDown().filter{it.isFile}.any{it.readBytes().contentEquals(bytes)})
            val material=runtime.store.get("native-material:"+AssistantIngress.triggerId(h.reference)) as JSONObject
            assertEquals(h.reference.messageId,material.getString("messageId"))
            assertEquals(1,material.getJSONArray("chatAttachments").length())
        }
    }
    @Test fun mainSessionRefusesAnUnnamedReferenceAndPointsAtTheWorkspaceRoot() {
        Fixture().use { h->
            val papers=File(h.root,"papers").apply{mkdirs()}
            File(papers,"paper.md").writeText("old-style reference is not a workspace")
            h.settings=h.settings.copy(agentDirectories=h.settings.agentDirectories+
                AgentDirectory(papers.path, WorkspacePermission.WRITE,projectId="papers"))
            val runtime=h.open();val info=h.main(runtime);val bridge=h.host().modelHost(runtime)
            val call=ToolCall("old","read","{\"ref\":\"workspace/source/path/paper.md\"}")
            val result=bridge.tools(info,CancelSignal()).execute(call,"old-ref","request")
            assertFalse(result.text,result.succeeded)
            assertEquals("permission",result.errorCode)
            assertTrue("the refusal must name the rejected workspace: "+result.text,result.text.contains("paper.md"))
            assertTrue("the refusal must teach the correct reference: "+result.text,result.text.contains("workspace/source"))
        }
    }
    @Test fun toolInstanceFencesReplacedAssignmentBeforeItsNextEffect() {
        Fixture().use { h->
            val runtime=h.open();val worker=h.worker(runtime);val bridge=h.host().modelHost(runtime)
            val tools=bridge.tools(worker,CancelSignal())
            runtime.command {
                val ticket=runtime.store.tickets.get("ticket")!!
                ticket.assignments+=Assignment("replacement","pending",ticket.createdAt)
                runtime.store.tickets.save(ticket)
            }.get(5,TimeUnit.SECONDS)
            assertThrows(IllegalStateException::class.java){tools.execute(ToolCall("create","card","{\"card\":\"No\",\"do\":{\"create\":\"<p>No</p>\"}}"),"old-assignment","request")}
            assertNull(h.cards.document("No"));assertNull(runtime.store.get("native-tool-receipt:old-assignment"))
        }
    }
    @Test fun independentWorkspacesNeverShareSourceContextOrReceipts() {
        Fixture("alpha").use { a->Fixture("beta").use { b->
            val one=a.open();val two=b.open()
            a.submit(one)
            assertEquals(1,a.manager.read(a.workspaceRef).get(5,TimeUnit.SECONDS).getJSONArray("triggers").length())
            assertEquals(0,b.manager.read(b.workspaceRef).get(5,TimeUnit.SECONDS).getJSONArray("triggers").length())
            assertNotEquals(one.config.stateDirectory,two.config.stateDirectory)
            assertNull(two.store.triggers.get(AssistantIngress.triggerId(a.reference)))
        } }
    }
    @Test fun shutdownCancelsAQueuedOpenBeforeAnyDatabaseIsCreated() {
        Fixture().use { h->
            val tasks=java.util.ArrayDeque<Runnable>()
            val manager=DesktopWorkspaces(File(h.state,"queued"),{h.host()},{h.initial},java.util.concurrent.Executor{tasks.add(it)})
            val pending=manager.runtime(h.workspaceRef)
            assertFalse(pending.isDone)
            val stopping=manager.shutdown();assertFalse(stopping.isDone)
            while(tasks.isNotEmpty())tasks.removeFirst().run()
            stopping.get(5,TimeUnit.SECONDS)
            assertThrows(ExecutionException::class.java){pending.get(5,TimeUnit.SECONDS)}
            assertFalse(File(h.state,"queued/superagent-workspaces").exists())
            trace("cancel-open",listOf("DH01" to "Opening","DH13" to "Closed"),JSONObject().put("shutdownComplete",stopping.isDone)
                .put("stateDirectoryExists",File(h.state,"queued/superagent-workspaces").exists()))
        }
    }
    @Test fun stateDirectoryLinkCannotRedirectANewIdentityIntoAnOldLibrary() {
        Fixture().use { h->
            val old=File(h.root,"old-library").apply{mkdirs()}
            val sentinel=File(old,"keep").apply{writeText("unchanged")}
            java.nio.file.Files.createSymbolicLink(File(h.state,"superagent-workspaces").toPath(),old.toPath())
            assertThrows(ExecutionException::class.java){h.open()}
            assertEquals("unchanged",sentinel.readText())
            assertEquals(listOf("keep"),old.listFiles()!!.map{it.name})
        }
    }
    @Test fun readSeparatesEngineEvaluationFromActualMasterExecutionAndSilentNotices() {
        Fixture().use { h->
            h.initial=h.initial.copy(paused=false)
            val release=CountDownLatch(1);h.modelRelease=release
            val runtime=h.open()
            val failures=CopyOnWriteArrayList<String>()
            runtime.sessions.subscribe(object:NativeSessionListener { override fun error(sessionId:String,failure:Throwable) { failures+=failure.toString() } })
            try {
                h.submit(runtime)
                val entered=h.modelEntered.await(5,TimeUnit.SECONDS)
                assertTrue("Native failures=$failures; snapshot="+h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS),entered)
                val active=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS)
                snapshotEvidence("running",active)
                val master=active.getJSONObject("master")
                assertTrue(master.getBoolean("exists"));assertTrue(master.getBoolean("persisted"));assertTrue(master.getBoolean("running"))
                assertEquals("running",master.getJSONObject("turnStatus").getString("state"))
                assertFalse(master.getBoolean("needsResume"));assertFalse(master.getJSONObject("recovery").getBoolean("needed"))
                assertEquals(1,active.getJSONObject("engine").getInt("evaluatingCount"))
                assertEquals(0,active.getJSONArray("tickets").length())
            } finally { release.countDown() }
            runtime.sessions.whenIdle(runtime.masterId).toCompletableFuture().get(5,TimeUnit.SECONDS)
            runtime.sessions.inject(runtime.masterId,"silent-observation","Persisted silent notice","notice").get(5,TimeUnit.SECONDS)
            val idle=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS)
            snapshotEvidence("idle-with-evaluation-and-notice",idle)
            val master=idle.getJSONObject("master")
            assertEquals(1,idle.getJSONObject("engine").getInt("evaluatingCount"))
            assertEquals("ready",idle.getJSONObject("health").getJSONObject("runtime").getString("state"))
            assertFalse(master.getBoolean("running"));assertFalse(master.getBoolean("needsResume"))
            assertEquals("completed",master.getJSONObject("turnStatus").getString("state"))
            assertEquals(0,master.getJSONObject("pending").getInt("nextTurn"));assertEquals(0,master.getJSONObject("pending").getInt("nextStep"))
            assertEquals(1,h.requests.size)
        }
    }
    @Test fun readExposesModelOpenFailureBeforeAnyTicketAndRetainsRecoveryAcrossRestart() {
        Fixture().use { h->
            var runtime=h.open()
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(assistant=h.model.copy(apis=emptyMap())))
            runtime.sessions.prompt(runtime.masterId,"model-config-failure","Read this pending input",DeliveryMode.Queue).toCompletableFuture().get(5,TimeUnit.SECONDS)
            runtime.sessions.whenIdle(runtime.masterId).toCompletableFuture().get(5,TimeUnit.SECONDS)
            var snapshot=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS)
            snapshotEvidence("failed-before-model-request",snapshot)
            var master=snapshot.getJSONObject("master")
            assertFalse(master.getBoolean("running"));assertTrue(master.getBoolean("needsResume"))
            assertEquals("failed",master.getJSONObject("turnStatus").getString("state"))
            assertEquals(1,master.getJSONObject("pending").getInt("nextTurn"))
            assertEquals(0,snapshot.getJSONArray("tickets").length());assertTrue(h.requests.isEmpty())
            val error=master.getJSONObject("lastError")
            assertEquals("IllegalStateException",error.getString("type"))
            assertTrue(error.getString("message").isNotBlank())
            h.manager.stop(h.workspaceRef).get(10,TimeUnit.SECONDS)
            runtime=h.open()
            snapshot=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS);master=snapshot.getJSONObject("master")
            snapshotEvidence("unconfigured-after-restart",snapshot)
            assertFalse(master.getBoolean("exists"));assertTrue(master.getBoolean("persisted"));assertFalse(master.getBoolean("running"))
            assertTrue(master.getBoolean("needsResume"));assertTrue(error.similar(master.getJSONObject("lastError")))
            h.manager.stop(h.workspaceRef).get(10,TimeUnit.SECONDS)
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(assistant=h.model))
            runtime=h.open();runtime.sessions.whenIdle(runtime.masterId).toCompletableFuture().get(5,TimeUnit.SECONDS)
            master=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS).getJSONObject("master")
            snapshotEvidence("recovered",master)
            assertEquals("completed",master.getJSONObject("turnStatus").getString("state"))
            assertFalse(master.getBoolean("running"));assertFalse(master.getBoolean("needsResume"));assertTrue(master.isNull("lastError"))
            assertEquals(1,h.requests.size)
        }
    }
    @Test fun readBoundsQueriesAndReturnsTheNewestTicketsAndPendingReplies() {
        Fixture().use { h->
            val runtime=h.open();h.worker(runtime)
            val receipt=h.submit(runtime)
            val channel=runtime.store.triggers.get(receipt.triggerId)!!.channel!!
            val large="Long report 中文🙂\n".repeat(2500)
            runtime.command {
                val original=runtime.store.tickets.get("ticket")!!
                for(index in 0 until 35) {
                    runtime.store.tickets.save(original.copy(id="ticket-$index",title="Newest sample $index "+large,
                        assignments=mutableListOf(original.assignments.single().copy(report=Report("progress",large,original.createdAt))),
                        attention=Attention("attention-$index",large),inputs=mutableListOf(TicketInput("input-$index","note",original.createdAt,note=large))))
                    runtime.outbox.send(OutboundMessage("pending-$index",channel,large,"reply"))
                }
            }.get(5,TimeUnit.SECONDS)
            val snapshot=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS)
            snapshotEvidence("bounded-records",snapshot)
            assertEquals(30,snapshot.getJSONArray("tickets").length());assertEquals("ticket-34",snapshot.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"))
            assertTrue(snapshot.toString().length.toString(),snapshot.toString().length<100_000)
            val card=snapshot.getJSONArray("tickets").getJSONObject(0)
            assertFalse(card.has("inputs"));assertFalse(card.has("assignments"));assertEquals(large.length,card.getInt("result_chars"))
            assertEquals("ticket/ticket-34/result",card.getString("read"))
            assertEquals(large,runtime.store.tickets.get("ticket-34")!!.assignments.single().report!!.summary)
            assertTrue(snapshot.getJSONObject("limits").getBoolean("ticketsHasMore"))
            assertEquals(30,snapshot.getJSONArray("waiting").length());assertTrue(snapshot.getJSONObject("limits").getBoolean("waitingHasMore"))
            assertEquals(1,h.manager.read(h.workspaceRef,"ticket-0").get(5,TimeUnit.SECONDS).getJSONArray("tickets").length())
            assertThrows(ExecutionException::class.java){h.manager.read(h.workspaceRef,"x".repeat(1025)).get(5,TimeUnit.SECONDS)}
        }
    }
    @Test fun panelPageReadsOnlyPageTicketsWhilePreservingTotalsPagingSearchAndResultCards() {
        val telemetry = QueryTelemetry()
        Fixture("panel-page").use { h ->
            h.databaseWrapper = telemetry::wrap
            val runtime = h.open()
            h.worker(runtime)
            val active = runtime.command { runtime.store.tickets.get("ticket")!! }.get(5, TimeUnit.SECONDS)
            val cardId = "card-result"
            runtime.command {
                val ticket = runtime.store.tickets.get("ticket")!!
                val report = Report("ready", "Ready result", ticket.createdAt)
                ticket.assignments.single().report = report
                runtime.store.tickets.save(ticket)
                runtime.store.set("report-deliverables:${ticket.id}:${report.at}", JSONArray().put(
                    JSONObject().put("kind", "card").put("name", "Result card").put("cardId", cardId)))
            }.get(5, TimeUnit.SECONDS)
            var added = 0
            val results = mutableListOf<JSONObject>()
            for (ended in listOf(100, 10000)) {
                runtime.command {
                    runtime.store.atomic {
                        while (added < ended) {
                            runtime.store.tickets.save(active.copy(id = "ended-$added", title = "Ended $added",
                                ended = TicketEnd("2026-12-01T00:00:01.000Z", "human", "stopped")))
                            added++
                        }
                    }
                }.get(5, TimeUnit.SECONDS)
                telemetry.reset()
                val started = System.nanoTime()
                val page = h.manager.read(h.workspaceRef, null, 0L) { _, items ->
                    mapOf(cardId to "Result card")
                }.get(5, TimeUnit.SECONDS)
                val elapsedNs = System.nanoTime() - started
                val ticketStatements = telemetry.matching("FROM ticket")
                val valueRows = ticketStatements.filter { it.rows >= 0 }.sumOf { it.rows }
                val metric = JSONObject().put("ended", ended).put("elapsedNs", elapsedNs)
                    .put("valueRows", valueRows).put("statementCount", ticketStatements.size)
                    .put("statements", JSONArray(ticketStatements.map {
                        JSONObject().put("sql", it.sql).put("rows", it.rows)
                    }))
                writeMetric("item4-panel-page-$ended", metric)
                results.add(metric)
                assertEquals(30, page.getJSONArray("tickets").length())
                assertEquals(ended + 1, page.getInt("tickets_total"))
                assertEquals(0L, page.getLong("offset"))
                assertTrue(page.getBoolean("has_more"))
                assertEquals("ended-${ended - 1}", page.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"))
            }
            assertEquals("page must decode only the page: $results", listOf(30, 30), results.map { it.getInt("valueRows") })
            val second = h.manager.read(h.workspaceRef, null, 30L).get(5, TimeUnit.SECONDS)
            assertEquals(30, second.getJSONArray("tickets").length())
            assertEquals(30L, second.getLong("offset"))
            assertEquals("ended-${10000 - 31}", second.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"))
            assertTrue(second.getBoolean("has_more"))
            assertEquals(10001, second.getInt("tickets_total"))
            val beyond = h.manager.read(h.workspaceRef, null, 10050L).get(5, TimeUnit.SECONDS)
            assertEquals(0, beyond.getJSONArray("tickets").length())
            assertEquals(10050L, beyond.getLong("offset"))
            assertFalse(beyond.getBoolean("has_more"))
            assertEquals(10001, beyond.getInt("tickets_total"))
            val atEnd = h.manager.read(h.workspaceRef, null, 10000L) { _, _ -> mapOf(cardId to "Result card") }.get(5, TimeUnit.SECONDS)
            assertEquals(1, atEnd.getJSONArray("tickets").length())
            assertEquals(active.id, atEnd.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"))
            assertEquals(mapOf(cardId to "Result card"),
                atEnd.getJSONArray("tickets").getJSONObject(0).getJSONObject("resultCards").let { o -> o.keys().asSequence().associateWith { o.getString(it) } })
            val lastPage = h.manager.read(h.workspaceRef, null, 10000L).get(5, TimeUnit.SECONDS)
            assertFalse(lastPage.getBoolean("has_more"))
            val single = h.manager.read(h.workspaceRef, "ended-70").get(5, TimeUnit.SECONDS)
            assertEquals(listOf("ended-70"), (0 until single.getJSONArray("tickets").length())
                .map { single.getJSONArray("tickets").getJSONObject(it).getString("ticket_id") })
            assertEquals(10001, single.getInt("tickets_total"))
            assertFalse(single.has("offset"))
        }
    }

    @Test fun reportPagesReassembleTheOriginalAndPreserveOffsetsBeyondTheEnd() {
        Fixture().use { h->
            val runtime=h.open();h.worker(runtime)
            val original="Original line 中文🙂\r\n".repeat(1800)+"The final line"
            runtime.command {
                val ticket=runtime.store.tickets.get("ticket")!!
                ticket.assignments.single().report=Report("progress",original,ticket.createdAt)
                runtime.store.tickets.save(ticket)
            }.get(5,TimeUnit.SECONDS)
            var query:String?="ticket/ticket/result"
            var offset=0L;val reconstructed=StringBuilder();val queries=mutableSetOf<String>();var count=0
            while(query!=null) {
                assertTrue(queries.add(query))
                val page=h.manager.read(h.workspaceRef,query).get(5,TimeUnit.SECONDS)
                assertEquals(original.length,page.getInt("total_chars"));assertEquals(offset,page.getLong("offset"))
                val text=page.getString("text");assertTrue(text.length<=4000)
                assertFalse(text.lastOrNull()?.isHighSurrogate()==true)
                reconstructed.append(text);offset+=text.length;count++
                query=if(page.isNull("next_query"))null else page.getString("next_query")
            }
            assertTrue(count>2);assertEquals(original,reconstructed.toString())
            val past=h.manager.read(h.workspaceRef,"ticket/ticket/result#9223372036854775807").get(5,TimeUnit.SECONDS)
            assertEquals(Long.MAX_VALUE,past.getLong("offset"));assertEquals("",past.getString("text"));assertTrue(past.isNull("next_query"))
            assertEquals(original.length,past.getInt("total_chars"))
            snapshotEvidence("report-paging",JSONObject().put("pages",count).put("total_chars",original.length)
                .put("reassembledExactly",original==reconstructed.toString()).put("pastEnd",past))
        }
    }
    @Test fun invalidPageOffsetsAndChangedReportRevisionsAreRefused() {
        Fixture().use { h->
            val runtime=h.open();h.worker(runtime)
            fun report(text:String)=runtime.command {
                val ticket=runtime.store.tickets.get("ticket")!!
                ticket.assignments.single().report=Report("progress",text,ticket.createdAt);runtime.store.tickets.save(ticket)
            }.get(5,TimeUnit.SECONDS)
            report("🙂"+"A".repeat(7000))
            val next=h.manager.read(h.workspaceRef,"ticket/ticket/result").get(5,TimeUnit.SECONDS).getString("next_query")
            for(query in listOf("ticket/ticket/result#-1","ticket/ticket/result#bad","ticket/ticket/result#1",
                "ticket/ticket/result#9223372036854775808","ticket/ticket/result#0#2")) {
                assertThrows(ExecutionException::class.java){h.manager.read(h.workspaceRef,query).get(5,TimeUnit.SECONDS)}
            }
            report("A different report".repeat(400))
            assertThrows(ExecutionException::class.java){h.manager.read(h.workspaceRef,next).get(5,TimeUnit.SECONDS)}
            assertTrue(h.manager.read(h.workspaceRef,"ticket/ticket/result").get(5,TimeUnit.SECONDS).getString("text").startsWith("A different report"))
        }
    }
    @Test fun displayedMasterFailureUsesTheRegisteredDiagnosticSecretRedactor() {
        Fixture().use { h->
            val runtime=h.open()
            h.modelFailure=IllegalStateException("provider rejected orchestrator-secret; detail remains useful")
            runtime.sessions.prompt(runtime.masterId,"redacted-failure","Request",DeliveryMode.Queue).toCompletableFuture().get(5,TimeUnit.SECONDS)
            runtime.sessions.whenIdle(runtime.masterId).toCompletableFuture().get(5,TimeUnit.SECONDS)
            val snapshot=h.manager.read(h.workspaceRef).get(5,TimeUnit.SECONDS)
            snapshotEvidence("redacted-error",snapshot)
            val detail=snapshot.getJSONObject("master").getJSONObject("lastError").getString("message")
            assertTrue(detail,detail.contains("provider rejected"))
            assertTrue(detail,detail.contains("detail remains useful"))
            assertFalse(snapshot.toString().contains("orchestrator-secret"))
            assertFalse(runtime.inbox.state(runtime.masterId,"last-error")!!.contains("orchestrator-secret"))
        }
    }
    @Test fun mainCardAndItsShellCliCanReadButCannotMutateTheAuthorizedLibrary() {
        Fixture().use { h->
            val runtime=h.open();h.cards.create("Existing","<p>Preserved</p>")
            val tools=h.host().modelHost(runtime).tools(h.main(runtime),CancelSignal())
            val read=tools.execute(ToolCall("read-card","card","{\"card\":\"Existing\",\"do\":{\"source\":true}}"),"main-read","request")
            assertTrue(read.text,read.succeeded);assertTrue(read.text.contains("Preserved"))
            val create=tools.execute(ToolCall("write-card","card","{\"card\":\"Forbidden\",\"do\":{\"create\":\"<p>No</p>\"}}"),"main-write","request")
            assertFalse(create.succeeded);assertEquals("permission",create.errorCode);assertNull(h.cards.document("Forbidden"))
            val cli=tools.execute(ToolCall("cli-write","shell",JSONObject().put("command","printf '<p>No</p>' | reduction card create ForbiddenCli").put("timeoutSeconds",30).toString()),"main-cli","request")
            assertFalse(cli.text,cli.succeeded);assertNull(h.cards.document("ForbiddenCli"))
            assertTrue(h.cards.document("Existing")!!.contains("Preserved"))
            val nested=runtime.store.keys("native-tool-receipt:").map{runtime.store.get(it) as JSONObject}
                .filter{it.getJSONObject("identity").getJSONObject("call").getJSONObject("function").getString("name")=="card"}
            assertTrue(nested.any{it.getJSONObject("result").optString("errorCode")=="permission"})
        }
    }
    @Test fun mainShellRefusesSleepBeforeLaunching() {
        Fixture().use { h->
            val runtime=h.open();val tools=h.host().modelHost(runtime).tools(h.main(runtime),CancelSignal())
            val shell=tools.declarations().single{it.name=="shell"}
            assertFalse(shell.parameters.single{it.name=="timeoutSeconds"}.required)
            val cases=listOf(JSONObject().put("command","sleep 1; printf forbidden > /work/sleep.txt").put("timeoutSeconds",30),
                JSONObject().put("command","if true; then /usr/bin/sleep 1; fi").put("timeoutSeconds",30))
            for((index,args) in cases.withIndex()) {
                val result=tools.execute(ToolCall("refuse-$index","shell",args.toString()),"main-refuse-$index","request")
                assertFalse(result.succeeded);assertEquals("permission",result.errorCode)
            }
            assertTrue(File(runtime.config.stateDirectory,"orchestrator-work").listFiles().orEmpty().isEmpty())
            val quoted=tools.execute(ToolCall("quoted-sleep","shell","{\"command\":\"printf sleep\",\"timeoutSeconds\":30}"),"main-quoted","request")
            assertTrue(quoted.text,quoted.succeeded)
            assertTrue(quoted.text.contains("sleep"))
            val worker=h.host().modelHost(runtime).tools(h.worker(runtime),CancelSignal())
            assertRoleToolDeclarations(tools.declarations(), worker.declarations())
        }
    }
    /** Every session kind shares one default wait and accepts a longer requested wait. */
    @Test fun shellDeclarationUsesOneDefaultAndAcceptsLongWaits() {
        Fixture().use { h->
            h.enableJobs=true
            val runtime=h.open();val modelHost=h.openedHost.modelHost(runtime)
            fun check(info:SessionInfo) {
                val tools=modelHost.tools(info,CancelSignal())
                val probe=tools.execute(ToolCall("declared-${info.id}","shell",
                    JSONObject().put("command","printf ok").toString()),"declared-${info.id}","request")
                assertTrue(probe.text,probe.succeeded)
                val declared=JSONObject(probe.text)
                assertFalse(declared.has("maximumTimeoutSeconds"))
                assertEquals(35,declared.getInt("defaultTimeoutSeconds"))
                for (seconds in listOf(61, 4000)) {
                    val longer=tools.execute(ToolCall("longer-$seconds-${info.id}","shell",
                        JSONObject().put("command","printf ok").put("timeoutSeconds",seconds).toString()),
                        "longer-$seconds-${info.id}","request")
                    assertTrue("${info.id} must accept a $seconds second wait: ${longer.text}",longer.succeeded)
                }
            }
            check(h.main(runtime))
            check(h.worker(runtime))
        }
    }
    @Test fun roleModelValidationIsPureAndNeverBorrowsAnotherRolesCredentials() {
        Fixture().use { h->
            val runtime=h.open();val host=h.host()
            val before=runtime.store.settings().encode();val history=runtime.store.settingsHistory().size;val keys=runtime.store.keys("").toSet()
            host.validateRoleModel(runtime,SessionRole.orchestrator,RoleModel("deepseek","candidate-orchestrator","high"))
            host.validateRoleModel(runtime,SessionRole.worker,RoleModel("deepseek","candidate-worker","low"))
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(worker=h.worker.copy(apis=emptyMap())))
            assertThrows(IllegalArgumentException::class.java){host.validateRoleModel(runtime,SessionRole.worker,RoleModel("deepseek","candidate-worker"))}
            host.validateRoleModel(runtime,SessionRole.orchestrator,RoleModel("deepseek","candidate-orchestrator"))
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(worker=h.worker,
                assistant=h.model.copy(apis=mapOf("deepseek" to h.model.apis.getValue("deepseek").copy(key="")))))
            assertThrows(IllegalStateException::class.java){host.validateRoleModel(runtime,SessionRole.orchestrator,RoleModel("deepseek","candidate-orchestrator"))}
            host.validateRoleModel(runtime,SessionRole.worker,RoleModel("deepseek","candidate-worker"))
            assertEquals(before,runtime.store.settings().encode());assertEquals(history,runtime.store.settingsHistory().size)
            assertEquals(keys,runtime.store.keys("").toSet());assertTrue(h.requests.isEmpty())
            h.authorized=false
            assertThrows(IllegalStateException::class.java){host.validateRoleModel(runtime,SessionRole.worker,RoleModel("deepseek","candidate-worker"))}
        }
    }
    @Test fun roleModelValidationRejectsUnknownModelsUnsupportedReasoningAndInvalidSavedOptions() {
        Fixture().use { h->
            val runtime=h.open();val host=h.host()
            val before=runtime.store.settings().encode()
            for(candidate in listOf(RoleModel("not-installed","model"),RoleModel("deepseek",""),
                RoleModel("deepseek","model","medium"))) {
                assertThrows(RuntimeException::class.java){host.validateRoleModel(runtime,SessionRole.orchestrator,candidate)}
            }
            val invalid=h.model.apis.getValue("deepseek").copy(pluginOptions=ModelPluginOptions("deepseek",JSONObject().put("reasoning_effort","invalid")))
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(assistant=h.model.copy(apis=mapOf("deepseek" to invalid))))
            assertThrows(ModelFailure::class.java){host.validateRoleModel(runtime,SessionRole.orchestrator,RoleModel("deepseek","model"))}
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(assistant=h.model.copy(apis=mapOf("deepseek" to invalid.copy(
                baseUrl="https://user:password@fixture.invalid/v1",pluginOptions=ModelPluginOptions())))))
            assertThrows(IllegalStateException::class.java){host.validateRoleModel(runtime,SessionRole.orchestrator,RoleModel("deepseek","model"))}
            assertEquals(before,runtime.store.settings().encode());assertTrue(h.requests.isEmpty())
        }
    }
    @Test fun modelCatalogContainsOnlyPublicLocalFactsAndExplicitUnavailableReasons() {
        Fixture().use { h->
            val host=h.host()
            h.settings=h.settings.copy(roleModels=h.settings.roleModels.copy(
                assistant=h.model.copy(apis=h.model.apis+("deepseek" to ModelApi("https://api.deepseek.com/v1","saved-deepseek-model",""))),
                worker=h.worker.copy(apis=h.worker.apis+("deepseek" to ModelApi("https://worker.invalid/v1","worker-model","")))))
            val view=host.modelsView("deepseek")
            assertTrue(view.getBoolean("known"));assertFalse(view.getBoolean("available"))
            assertFalse(view.getBoolean("probed"));assertFalse(view.getBoolean("exhaustive"))
            val row=view.getJSONArray("models").getJSONObject(0)
            assertEquals("saved-deepseek-model",row.getString("model"));assertEquals("missing_credential",row.getString("reason"))
            assertEquals("orchestrator",row.getString("role"));assertFalse(row.getBoolean("localReady"))
            val unknown=host.modelsView("not-installed")
            assertFalse(unknown.getBoolean("known"));assertFalse(unknown.getBoolean("available"));assertEquals("not_installed",unknown.getString("reason"))
            assertEquals(0,unknown.getJSONArray("models").length())
            val all=host.modelsView()
            fun publicFields(value:Any?) {
                if(value is JSONObject)for(name in value.keySet()) {
                    assertFalse(name,name in setOf("key","apiKey","apiBase","base","baseUrl","options","pluginOptions","credential"))
                    publicFields(value.get(name))
                } else if(value is JSONArray)for(index in 0 until value.length())publicFields(value.get(index))
            }
            publicFields(all)
            for(secret in listOf("orchestrator-secret","worker-secret","https://fixture.invalid","https://worker.invalid"))assertFalse(all.toString().contains(secret))
            val deepseek=host.modelsView("deepseek").getJSONArray("models")
            assertEquals(setOf("saved-deepseek-model","worker-model"),(0 until deepseek.length()).map{deepseek.getJSONObject(it).getString("model")}.toSet())
            assertTrue(h.requests.isEmpty())
            snapshotEvidence("public-model-catalog",all)
        }
    }
    @Test fun workerShellStartsInTheActualPreparedExecutionTree() {
        Fixture().use { h->
            val runtime=h.open();val info=h.worker(runtime)
            File(info.directory,"prepared-tree.txt").writeText("prepared-root-sentinel")
            val command="set -eu; cd \"\$DSH_SUPERAGENT_DIR\"; cat prepared-tree.txt; printf '\\nCWD=%s\\n' \"\$PWD\""
            val result=h.host().modelHost(runtime).tools(info,CancelSignal()).execute(
                ToolCall("prepared-tree","shell",JSONObject().put("command",command).toString()),
                "prepared-tree-execution","request")
            snapshotEvidence("prepared-tree",JSONObject().put("directory",info.directory).put("result",result.text).put("succeeded",result.succeeded))
            assertTrue("Worker Shell cannot read the prepared root: "+result.text,result.succeeded)
            assertTrue(JSONObject(result.text).getString("output").contains("prepared-root-sentinel"))
            assertTrue(JSONObject(result.text).getString("output").contains("CWD="+DesktopRuntime.company.shellPath(info.directory)))
            assertEquals("prepared-root-sentinel",File(info.directory,"prepared-tree.txt").readText())
        }
    }
    /** docs/plugin/harness/superagent-delivery.md DV08: the worker starts at the real primary workspace; a read-only primary refuses writes and its draft stays writable. */
    @Test fun dv08ShellStartsInThePrimaryWorkspaceAndReadOnlyWritesAreRefused() {
        Fixture(beta=true).use { h->
            val runtime=h.open();val info=h.worker(runtime)
            val primary=h.workspace.canonicalPath
            val command="printf 'made here' > made.txt; printf 'CWD=%s\\n' \"\$PWD\""
            val writable=h.host().modelHost(runtime).tools(info,CancelSignal()).execute(
                ToolCall("dv08-writable","shell",JSONObject().put("command",command).toString()),"dv08-writable-execution","request")
            assertTrue(writable.text,writable.succeeded)
            assertEquals(primary,JSONObject(writable.text).getString("cwd"))
            assertTrue(writable.text,JSONObject(writable.text).getString("output").contains("CWD=$primary"))
            assertEquals("made here",File(h.workspace,"made.txt").readText())
            assertFalse(File(info.directory,"made.txt").exists())
        }
        Fixture("two", beta=true, userWritable=false).use { h->
            val runtime=h.open();val info=h.worker(runtime)
            val primary=h.workspace.canonicalPath
            val made=File(info.directory,"made.txt").path
            val command="cd "+shellQuote(primary)+"; printf 'CWD=%s\\n' \"\$PWD\"; "+
                "if printf 'made here' > made.txt 2>/dev/null; then echo WORKSPACE_WRITE_SUCCEEDED; else echo WORKSPACE_WRITE_REFUSED; fi; "+
                "printf 'made in work' > "+shellQuote(made)
            val readOnly=h.host().modelHost(runtime).tools(info,CancelSignal()).execute(
                ToolCall("dv08-read-only","shell",JSONObject().put("command",command).toString()),"dv08-read-only-execution","request")
            assertTrue(readOnly.text,readOnly.succeeded)
            assertEquals(primary,JSONObject(readOnly.text).getString("cwd"))
            assertFalse(readOnly.text,JSONObject(readOnly.text).getJSONObject("workspace").getBoolean("writable"))
            assertTrue(readOnly.text,JSONObject(readOnly.text).getString("output").contains("CWD=$primary"))
            assertTrue(readOnly.text,JSONObject(readOnly.text).getString("output").contains("WORKSPACE_WRITE_REFUSED"))
            assertEquals("made in work",File(info.directory,"made.txt").readText())
            assertFalse(File(h.workspace,"made.txt").exists())
        }
    }
    /** A file sent with the message is extra material under /input; the ticket's primary workspace stays the user's folder and stays writable. */
    @Test fun aChatAttachmentDoesNotReplaceOrLockTheWorkspaceFolder() {
        Fixture(beta=true).use { h->
            val bytes="Attached original".toByteArray()
            val attachment=h.source.transaction {
                val digest=putBlob(bytes.inputStream())
                val value=AttachmentRef(AttachmentId("attachment"),"attached.txt","text/plain",digest)
                put(PersonalMessage(MessageId(h.reference.messageId),"user","Research original",123456,listOf(value)));value
            }
            File(h.workspace,"own.txt").writeText("workspace-own-file")
            val runtime=h.open()
            val received=h.submit(runtime)
            val info=h.worker(runtime)
            runtime.command {
                runtime.store.tickets.save(runtime.store.tickets.get("ticket")!!
                    .copy(origin=Origin(received.triggerId,listOf(received.triggerId))))
            }.get(5,TimeUnit.SECONDS)
            val primary=h.workspace.canonicalPath
            val relative=TaskOriginals.attachmentPath(h.reference.messageId,
                com.mindtravel.reduction.runtime.api.workflow.OriginAttachment(attachment.id.value,attachment.filename,attachment.mediaType,attachment.content.value))
            val command="set -eu; cat "+shellQuote(File(h.workspace,"own.txt").path)+"; printf written > "+shellQuote(File(h.workspace,"made.txt").path)+"; "+
                "printf '\\nINPUTS=%s\\n' \"\$(find \"\$DSH_SUPERAGENT_INPUT\" -type f | wc -l)\"; "+
                "test \"\$(cat \"\$DSH_SUPERAGENT_INPUT/$relative\")\" = 'Attached original'; "+
                "if printf damaged > \"\$DSH_SUPERAGENT_INPUT/$relative\" 2>/dev/null; then exit 71; fi"
            val result=h.host().modelHost(runtime).tools(info,CancelSignal()).execute(
                ToolCall("attached","shell",JSONObject().put("command",command).put("timeoutSeconds",20).toString()),"attached-execution","request")
            assertTrue(result.text,result.succeeded)
            val shell=JSONObject(result.text)
            assertTrue(result.text,shell.getString("output").contains("workspace-own-file"))
            assertEquals(primary,shell.getString("cwd"))
            assertTrue(result.text,shell.getJSONObject("workspace").getBoolean("writable"))
            assertEquals("written",File(h.workspace,"made.txt").readText())
            assertEquals("Attached original",File(File(JSONObject(result.text).getJSONObject("input").getString("path")),relative).readText())
            assertTrue(result.text,Regex("INPUTS=(\\d+)").find(shell.getString("output"))!!.groupValues[1].toInt()>=1)
        }
    }
    @Test fun isolatedMaterialStaysReadableAcrossCommandsAndCardImport() {
        Fixture(beta = true).use { h ->
            h.enableJobs = true
            val bytes = "Stable material".toByteArray()
            val attachment = h.source.transaction {
                val digest = putBlob(bytes.inputStream())
                val value = AttachmentRef(AttachmentId("stable-material"), "material.png", "image/png", digest)
                put(PersonalMessage(MessageId(h.reference.messageId), "user", "Research original", 123456, listOf(value)))
                value
            }
            val runtime = h.open()
            val received = h.submit(runtime)
            val info = h.worker(runtime)
            runtime.command {
                runtime.store.tickets.save(runtime.store.tickets.get("ticket")!!
                    .copy(origin = Origin(received.triggerId, listOf(received.triggerId))))
            }.get(5, TimeUnit.SECONDS)
            val tools = h.openedHost.modelHost(runtime).tools(info, CancelSignal())
            val relative = TaskOriginals.attachmentPath(h.reference.messageId,
                com.mindtravel.reduction.runtime.api.workflow.OriginAttachment(
                    attachment.id.value, attachment.filename, attachment.mediaType, attachment.content.value))
            val first = tools.execute(ToolCall("first", "shell", JSONObject().put("command",
                "set -eu; cat \"\$DSH_SUPERAGENT_INPUT/$relative\"; printf '\\nENV=%s' \"\$DSH_SUPERAGENT_INPUT\"")
                .put("timeoutSeconds", 20).toString()), "first-execution", "request")
            assertTrue(first.text, first.succeeded)
            val firstObject = JSONObject(first.text)
            val inputPath = firstObject.getJSONObject("input").getString("path")
            assertTrue(first.text, firstObject.getString("output").contains("Stable material"))
            assertTrue(first.text, firstObject.getString("output").contains("ENV=$inputPath"))
            val jobId = key("native-shell-job", "first-execution")
            val oldJob = File(runtime.config.stateDirectory, "tool-state/${key(info.id)}/jobs/$jobId")
            oldJob.mkdirs()
            File(oldJob, "old-secret.txt").writeText("OLD-JOB-SECRET")
            val unauthorized = File(runtime.config.stateDirectory, "originals/unauthorized-secret.txt").apply {
                parentFile.mkdirs(); writeText("UNAUTHORIZED-SECRET")
            }
            val second = tools.execute(ToolCall("second", "shell", JSONObject().put("command",
                "set -eu; cat " + shellQuote(File(inputPath, relative).path) + "; " +
                    "printf '\\nINPUT=%s\\n' \"\$DSH_SUPERAGENT_INPUT\"; " +
                    "if cat " + shellQuote(File(oldJob, "old-secret.txt").path) + " >/dev/null 2>&1; then echo READ_OLD_JOB; else echo HIDDEN_OLD_JOB; fi; " +
                    "if cat " + shellQuote(unauthorized.path) + " >/dev/null 2>&1; then echo READ_UNAUTHORIZED; else echo HIDDEN_UNAUTHORIZED; fi")
                .put("timeoutSeconds", 20).toString()), "second-execution", "request")
            assertTrue(second.text, second.succeeded)
            val output = JSONObject(second.text).getString("output")
            assertTrue(second.text, output.contains("Stable material"))
            assertTrue(second.text, output.contains("INPUT=$inputPath"))
            assertTrue(second.text, output.contains("HIDDEN_OLD_JOB"))
            assertTrue(second.text, output.contains("HIDDEN_UNAUTHORIZED"))
            assertEquals(inputPath, JSONObject(second.text).getJSONObject("input").getString("path"))
            val created = tools.execute(ToolCall("create", "card", JSONObject().put("card", "Knowledge/Material")
                .put("do", JSONObject().put("create", "<p>material</p>")).toString()), "create-card-execution", "request")
            assertTrue(created.text, created.succeeded)
            // A body change carries the revision returned by reading the card first.
            fun revision(): String {
                val read = tools.execute(ToolCall("read-" + System.nanoTime(), "card", JSONObject().put("card", "Knowledge/Material")
                    .put("do", JSONObject().put("source", true)).toString()), "read-card-" + System.nanoTime(), "request")
                assertTrue(read.text, read.succeeded)
                return JSONObject(read.text).getString("revision")
            }
            val media = tools.execute(ToolCall("media", "card", JSONObject().put("card", "Knowledge/Material")
                .put("do", JSONObject().put("media", File(inputPath, relative).path).put("caption", "material").put("revision", revision()))
                .toString()), "media-card-execution", "request")
            assertTrue(media.text, media.succeeded)
            assertEquals(listOf("material.png"), h.cards.listAttachments("Knowledge/Material").map { it.filename })
            val denied = tools.execute(ToolCall("media-denied", "card", JSONObject().put("card", "Knowledge/Material")
                .put("do", JSONObject().put("media", unauthorized.path).put("revision", revision())).toString()), "media-denied-execution", "request")
            assertFalse(denied.text, denied.succeeded)
        }
    }

    /** A shell call the host will not run comes back as a result the model can correct; it must not end the work. */
    @Test fun aShellCallOutsideItsLimitsIsRefusedWithAReasonInsteadOfFailingTheWork() {
        Fixture(beta=true).use { h->
            val runtime=h.open();val info=h.worker(runtime);val tools=h.host().modelHost(runtime).tools(info,CancelSignal())
            fun refused(id:String,arguments:JSONObject,vararg words:String) {
                val result=tools.execute(ToolCall(id,"shell",arguments.toString()),"$id-execution","request")
                assertFalse(result.text,result.succeeded)
                assertEquals("invalid_arguments",result.errorCode)
                for(word in words)assertTrue(result.text,word in result.text)
            }
            refused("blank",JSONObject().put("command","  "),"command")
            val longWait=tools.execute(ToolCall("slow","shell",JSONObject().put("command","printf ok").put("timeoutSeconds",4000).toString()),"slow-execution","request")
            assertTrue(longWait.text,longWait.succeeded)
            val unknown=tools.execute(ToolCall("unknown","shell",JSONObject().put("command","printf ok").put("cwd","/tmp").toString()),"unknown-execution","request")
            assertTrue(unknown.text,unknown.succeeded)
            // A whole report written in one command is ordinary work: its length is not a reason to refuse.
            val body="长".repeat(40000)
            val long=tools.execute(ToolCall("long","shell",JSONObject().put("command","cat > big.txt <<'EOF'\n$body\nEOF").toString()),"long-execution","request")
            assertTrue(long.text.take(400),long.succeeded)
            assertEquals(body+"\n",File(h.workspace,"big.txt").readText())
        }
    }
    @Test fun workerShellReceivesTheTicketExecutionEnvironment() {
        Fixture().use { h->
            h.initial=h.initial.copy(executor=h.initial.executor.copy(blockedCommands=listOf("curl","wget")))
            val runtime=h.open();val info=h.worker(runtime)
            val command="printf 'DIR=%s\\nNAME=%s\\nTICKET=%s\\nBLOCKED=%s\\n' \"\${DSH_SUPERAGENT_DIR-}\" \"\${DSH_SUPERAGENT_NAME-}\" \"\${DSH_SUPERAGENT_TICKET-}\" \"\${DSH_SUPERAGENT_BLOCKED_COMMANDS-}\""
            val result=h.host().modelHost(runtime).tools(info,CancelSignal()).execute(
                ToolCall("ticket-env","shell",JSONObject().put("command",command).toString()),"ticket-env-execution","request")
            snapshotEvidence("ticket-environment",JSONObject().put("directory",info.directory).put("result",result.text))
            assertTrue(result.text,result.succeeded)
            val output=JSONObject(result.text).getString("output")
            assertTrue(output,output.contains("DIR="+DesktopRuntime.company.shellPath(info.directory)));assertTrue(output,output.contains("NAME=sample"))
            assertTrue(output,output.contains("TICKET=ticket"));assertTrue(output,output.contains("BLOCKED=curl wget"))
        }
    }
    @Test fun blockedCommandsAreRealShimsAndTheNextInvocationReadsTheChangedPolicy() {
        Fixture().use { h ->
            h.initial=h.initial.copy(executor=h.initial.executor.copy(blockedCommands=listOf("python3")))
            val runtime=h.open();val info=h.worker(runtime)
            val tools=h.host().modelHost(runtime).tools(info,CancelSignal())
            val command="cd \"\$DSH_SUPERAGENT_DIR\" && python3 -c 'open(\"executed\", \"w\").write(\"yes\")'"
            val blocked=tools.execute(ToolCall("blocked","shell",JSONObject().put("command",command).toString()),"blocked-execution","request")
            assertFalse(blocked.text,blocked.succeeded)
            assertTrue(JSONObject(blocked.text).getString("output").contains("blocked in this workspace"))
            assertFalse(File(info.directory,"executed").exists())
            runtime.command { runtime.store.saveSettings(runtime.store.settings().let { it.copy(executor=it.executor.copy(blockedCommands=emptyList())) }) }.get(5,TimeUnit.SECONDS)
            val enabled=tools.execute(ToolCall("enabled","shell",JSONObject().put("command",command).toString()),"enabled-execution","request")
            assertTrue(enabled.text,enabled.succeeded)
            assertEquals("yes",File(info.directory,"executed").readText())
            snapshotEvidence("blocked-command-change",JSONObject().put("blocked",JSONObject(blocked.text)).put("enabled",JSONObject(enabled.text)))
        }
    }
    @Test fun actualPrepareShellAndPromptUseTheSameDeclaredEnvironment() {
        Fixture(beta=true).use { h->
            val prepare="mkdir -p \"\$DSH_SUPERAGENT_DIR\"; printf '%s|%s|%s' \"\$DSH_SUPERAGENT_NAME\" \"\$DSH_SUPERAGENT_TICKET\" \"\$DSH_SUPERAGENT_BLOCKED_COMMANDS\" > \"\$DSH_SUPERAGENT_DIR/prepared.txt\""
            h.initial=h.initial.copy(executor=h.initial.executor.copy(prepare=prepare,blockedCommands=listOf("curl","wget")))
            h.ambientEnvironment=mapOf("ALLOWED_AMBIENT" to "ambient-value","PRIVATE_TOKEN" to "must-not-enter-process-or-prompt")
            File(h.workspace,"source.txt").writeText("input-original")
            val runtime=h.open();val info=h.worker(runtime);java.nio.file.Files.delete(File(info.directory).toPath())
            h.authorizeCommand={ owner,request->
                val work=File(owner.config.stateDirectory,"work").canonicalFile
                check(DesktopRuntime.company.localPath(request.directory).canonicalFile.toPath().startsWith(work.toPath()))
                WorkspaceCommandAccess(listOf(WorkspaceCommandMount(work,true)),emptyList(),checkCurrent={check(h.authorized)})
            }
            val registration=runtime.sources.register(SourceKind("fixture",Localized("夹具","Fixture"),Localized("环境","Environment"),parseConfig={it},
                environment=SourceEnvironment(listOf(VariableSpec("DECLARED_PUBLIC",Localized("来源变量","Source value"))),
                    {_,_->mapOf("DECLARED_PUBLIC" to "source-value","UNDECLARED_PRIVATE" to "not-declared")})))
            try {
                val host=h.host();val bridge=host.modelHost(runtime);val ticket=runtime.store.tickets.get("ticket")!!
                val environment=host.environment(ticket)
                host.directories(runtime).prepare(info.directory,prepare,environment,CancelSignal(),10_000).toCompletableFuture().get(20,TimeUnit.SECONDS)
                assertEquals("sample|ticket|curl wget",File(info.directory,"prepared.txt").readText())
                val privateFile=File(runtime.config.stateDirectory,"private-env-receipt").apply{writeText("private-original")}
                val hidden="'"+DesktopRuntime.company.shellPath(privateFile.path).replace("'","'\"'\"'")+"'"
                val primary=h.workspace.canonicalPath
                val command="set -eu; test \"\$PWD\" = "+shellQuote(primary)+"; cd \"\$DSH_SUPERAGENT_DIR\"; cat prepared.txt; "+
                    "test ! -e $hidden; if printf damaged > $hidden; then exit 91; fi; "+
                    "test ! -e \"\$DSH_SUPERAGENT_INPUT/source.txt\"; if printf damaged > \"\$DSH_SUPERAGENT_INPUT/source.txt\"; then exit 92; fi; "+
                    "test \"\$(cat "+shellQuote(File(h.workspace,"source.txt").path)+")\" = input-original; "+
                    "printf '\\nDIR=%s\\nNAME=%s\\nTICKET=%s\\nBLOCKED=%s\\nPUBLIC=%s\\nAMBIENT=%s\\nTOKEN=%s\\n' \"\$DSH_SUPERAGENT_DIR\" \"\$DSH_SUPERAGENT_NAME\" \"\$DSH_SUPERAGENT_TICKET\" \"\$DSH_SUPERAGENT_BLOCKED_COMMANDS\" \"\$DECLARED_PUBLIC\" \"\$ALLOWED_AMBIENT\" \"\${PRIVATE_TOKEN-}\""
                val result=bridge.tools(info,CancelSignal()).execute(ToolCall("after-prepare","shell",JSONObject().put("command",command).toString()),"after-prepare-execution","request")
                assertTrue(result.text,result.succeeded)
                val output=JSONObject(result.text).getString("output")
                assertFalse(JSONObject(result.text).has("variables"))
                assertTrue(output,output.contains("sample|ticket|curl wget"));assertTrue(output,output.contains("PUBLIC=source-value"))
                assertTrue(output,output.contains("DIR="+environment.getValue("DSH_SUPERAGENT_DIR")));assertTrue(output,output.contains("NAME=sample"))
                assertTrue(output,output.contains("TICKET=ticket"));assertTrue(output,output.contains("BLOCKED=curl wget"))
                assertTrue(output,output.contains("AMBIENT=ambient-value"));assertTrue(output,output.contains("TOKEN=\n"))
                assertEquals("private-original",privateFile.readText());assertEquals("input-original",File(h.workspace,"source.txt").readText())
                val displayed=host.publicEnvironment(runtime,ticket)
                assertEquals(setOf("DSH_SUPERAGENT_DIR","DSH_SUPERAGENT_INPUT","DSH_SUPERAGENT_NAME","DSH_SUPERAGENT_TICKET","DSH_SUPERAGENT_WORKSPACE","DSH_SUPERAGENT_BLOCKED_COMMANDS","DECLARED_PUBLIC"),displayed.map{it.key}.toSet())
                assertTrue(displayed.all{environment[it.key]==it.value})
                assertFalse(environment.containsKey("PRIVATE_TOKEN"));assertFalse(displayed.any{it.key=="ALLOWED_AMBIENT"})
                assertFalse(displayed.any{it.key=="UNDECLARED_PRIVATE"})
                assertEquals(setOf("DSH_SUPERAGENT_BLOCKED_COMMANDS","DECLARED_PUBLIC"),host.publicEnvironment(runtime).map{it.key}.toSet())
                h.rolePrompt={owner,session->environmentLines(host.publicEnvironment(owner,ticketOfSessionForTest(owner,session)))}
                runtime.sessions.ensure(info).toCompletableFuture().get(5,TimeUnit.SECONDS)
                runtime.sessions.prompt(info.id,"environment-instructions","Read the prepared environment",DeliveryMode.Queue).toCompletableFuture().get(5,TimeUnit.SECONDS)
                runtime.sessions.whenIdle(info.id).toCompletableFuture().get(5,TimeUnit.SECONDS)
                val actualPrompt=h.requests.last{it.diagnostic?.traceId=="trace-"+info.id}.messages.first{it.role==Role.SYSTEM}.content!!
                assertEquals(environmentLines(displayed),actualPrompt)
                assertFalse(actualPrompt.contains("ALLOWED_AMBIENT"));assertFalse(actualPrompt.contains("PRIVATE_TOKEN"));assertFalse(actualPrompt.contains("UNDECLARED_PRIVATE"))
                assertEquals(2,h.observed.count{it=="workspace.command"})
                snapshotEvidence("prepare-shell-prompt",JSONObject().put("prepared",File(info.directory,"prepared.txt").readText())
                    .put("shell",JSONObject(result.text)).put("modelSystemPrompt",actualPrompt)
                    .put("prompt",JSONArray(displayed.map{JSONObject().put("key",it.key).put("value",it.value).put("owner",it.owner)})))
            } finally { registration.close() }
        }
    }
    @Test fun nativeWorkRootCannotReadOrWritePrivateToolStateOrFrozenInputs() {
        Fixture(beta=true).use { h->
            File(h.workspace,"source.txt").writeText("input-original")
            val runtime=h.open();val info=h.worker(runtime);val bridge=h.host().modelHost(runtime);val tools=bridge.tools(info,CancelSignal())
            val created=tools.execute(ToolCall("private-card","card","{\"card\":\"PrivatePackage\",\"do\":{\"create\":\"<p>Frozen</p>\"}}"),"private-card-execution","request")
            assertTrue(created.text,created.succeeded)
            val receipt=runtime.store.get("native-tool-receipt:private-card-execution") as JSONObject
            val privateDirectory=File(receipt.getString("toolDirectory"))
            assertFalse(privateDirectory.canonicalFile.toPath().startsWith(File(info.directory).canonicalFile.toPath()))
            val sentinel=File(privateDirectory,"host-receipt-sentinel").apply{writeText("private-original")}
            fun frozen()=File(privateDirectory,"deliveries").walkTopDown().filter{it.isFile}.associate {
                it.relativeTo(privateDirectory).path to java.security.MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toList()
            }
            val before=frozen();assertTrue(before.isNotEmpty())
            val configSecret=File(h.state,"config/settings-key.v1").apply{parentFile.mkdirs();writeText("CONFIG-SECRET")}
            val sessionLibrary=File(h.state,"personal.sqlite3")
            val otherTask=File(h.state,"superagent-beta/work/other/secret.txt").apply{parentFile.mkdirs();writeText("OTHER-TASK-SECRET")}
            java.nio.file.Files.createSymbolicLink(File(info.directory,"private-link").toPath(),sentinel.toPath())
            runtime.store.set("private-work-test","unchanged")
            fun quote(text:String)="'"+text.replace("'","'\"'\"'")+"'"
            val hidden=quote(DesktopRuntime.company.shellPath(sentinel.path))
            val database=quote(DesktopRuntime.company.shellPath(File(runtime.config.stateDirectory,"orchestrator.sqlite").path))
            val config=quote(configSecret.path)
            val library=quote(sessionLibrary.path)
            val other=quote(otherTask.path)
            val workspaceSource=quote(File(h.workspace,"source.txt").path)
            val command="set -eu\ncd \"\$DSH_SUPERAGENT_DIR\"\n"+
                "if cat $hidden >/dev/null 2>&1; then exit 70; fi\ntest ! -e $hidden\nif printf damaged > $hidden; then exit 71; fi\n"+
                "if cat private-link >/dev/null 2>&1; then exit 72; fi\nif printf damaged > private-link; then exit 73; fi\n"+
                "if printf damaged > \"\$DSH_SUPERAGENT_INPUT/source.txt\"; then exit 74; fi\ntest ! -e \"\$DSH_SUPERAGENT_INPUT/source.txt\"\n"+
                "if cat $database >/dev/null 2>&1; then exit 75; fi\nif printf damaged > $database; then exit 76; fi\n"+
                "if cat $config >/dev/null 2>&1; then exit 77; fi\nif printf damaged > $config; then exit 78; fi\n"+
                "if cat $library >/dev/null 2>&1; then exit 79; fi\nif printf damaged > $library; then exit 80; fi\n"+
                "if cat $other >/dev/null 2>&1; then exit 81; fi\nif printf damaged > $other; then exit 82; fi\n"+
                "test \"\$(cat $workspaceSource)\" = input-original\nprintf work-ok > produced.txt\nprintf private-isolated"
            val result=tools.execute(ToolCall("private-attempt","shell",JSONObject().put("command",command).toString()),"private-attempt-execution","request")
            assertTrue(result.text,result.succeeded);assertTrue(JSONObject(result.text).getString("output").contains("private-isolated"))
            assertEquals("private-original",sentinel.readText());assertEquals(before,frozen())
            assertEquals("CONFIG-SECRET",configSecret.readText());assertEquals("OTHER-TASK-SECRET",otherTask.readText())
            assertEquals("unchanged",runtime.store.get("private-work-test"));assertEquals("work-ok",File(info.directory,"produced.txt").readText())
            assertEquals("input-original",File(h.workspace,"source.txt").readText())
            assertFalse(File(info.directory,"deliveries").exists());assertFalse(File(info.directory,"originals").exists())
            assertTrue(File(info.directory).listFiles().orEmpty().none{it.name.startsWith(".shell-input-")})
            snapshotEvidence("private-tool-isolation",JSONObject().put("shell",JSONObject(result.text)).put("privateFile",sentinel.readText())
                .put("frozenPackagesUnchanged",before==frozen()).put("storeSentinel",runtime.store.get("private-work-test")))
        }
    }
    @Test fun configuredExecutionRootUsesTheRealWindowsOrLinuxPath() {
        Fixture().use { h->
            val external=File(h.workspace,"external root 空间").apply{mkdirs()}
            h.initial=h.initial.copy(executor=h.initial.executor.copy(directory=DesktopRuntime.company.shellPath(external.path)))
            val runtime=h.open();h.worker(runtime)
            val logical=File(h.initial.executor.directory,"external-sample").path
            val actual=File(external,"external-sample").apply{mkdirs()}
            File(actual,"external-prepared.txt").writeText("external-prepared-sentinel")
            runtime.command {
                val ticket=runtime.store.tickets.get("ticket")!!
                ticket.execution=Execution("external-sample",logical,"");runtime.store.tickets.save(ticket)
            }.get(5,TimeUnit.SECONDS)
            val info=SessionInfo("worker-ticket",logical,"External",SessionRole.worker)
            val host=h.host();val bridge=host.modelHost(runtime)
            assertTrue(host.directories(runtime).exists(logical).toCompletableFuture().get(5,TimeUnit.SECONDS))
            val expected=actual.canonicalPath
            val command="set -eu; test \"\$PWD\" = "+shellQuote(expected)+"; cd \"\$DSH_SUPERAGENT_DIR\"; cat external-prepared.txt; printf '\\nDIR=%s\\n' \"\$DSH_SUPERAGENT_DIR\""
            val result=bridge.tools(info,CancelSignal()).execute(ToolCall("external-root","shell",JSONObject().put("command",command).toString()),"external-root-execution","request")
            assertTrue(result.text,result.succeeded)
            assertEquals(expected,JSONObject(result.text).getString("cwd"))
            assertTrue(JSONObject(result.text).getString("output").contains("external-prepared-sentinel"))
            snapshotEvidence("external-execution-root",JSONObject().put("logical",logical).put("actual",actual.path).put("shell",JSONObject(result.text)))
        }
    }
    private fun seedTextMessages(h: Fixture, runtime: WorkspaceRuntime, count: Int): List<String> =
        (1..count).map { index ->
            val id = "plain-$index"
            val at = 1_000_000L + index
            h.source.transaction { put(PersonalMessage(MessageId(id), "user", "plain-$index", at)) }
            val reference = AssistantMessageRef(h.source.libraryId.value,
                DesktopSuperAgentWorkspaceHost.CONVERSATION, id)
            h.submit(runtime, reference, "brief-$index").triggerId
        }

    @Test fun pureTextDeclarationsDoNotCaptureOriginalsForTwoOrFiftySources() {
        for (rows in listOf(2, 50)) Fixture("plain-sources-$rows").use { h ->
            val captured = AtomicInteger()
            h.attachmentCapture = WorkspaceAttachmentCapture { origin, objects, check ->
                captured.incrementAndGet()
                WorkspaceChatAttachments(h.source).capture(origin, objects, check)
            }
            val runtime = h.open()
            val triggers = seedTextMessages(h, runtime, rows)
            val tools = h.openedHost.modelHost(runtime).tools(h.main(runtime), CancelSignal())
            assertTrue(tools.declarations().any { it.name == "read" })
            assertEquals("rows=$rows", 0, captured.get())
            for (id in triggers) assertNull("rows=$rows trigger=$id", runtime.store.get("native-material:$id"))
            assertFalse("rows=$rows", File(runtime.config.stateDirectory, "originals").exists())
        }
    }

    @Test fun unknownMissingOrBrokenManifestIsNeverTreatedAsEmpty() {
        Fixture().use { h ->
            val runtime = h.open()
            val received = h.submit(runtime)
            val trigger = requireNotNull(runtime.store.triggers.get(received.triggerId))
            val tools = h.openedHost.modelHost(runtime).tools(h.main(runtime), CancelSignal())
            val cases = listOf(
                trigger.meta.toMutableMap().apply { remove("attachments") },
                trigger.meta.toMutableMap().apply { put("attachments", "broken") },
                trigger.meta.toMutableMap().apply { put("attachments", listOf("broken")) },
                trigger.meta.toMutableMap().apply { put("attachments", listOf(linkedMapOf("id" to "x"))) },
            )
            for (meta in cases) {
                runtime.store.triggers.save(trigger.copy(meta = meta))
                assertThrows(RuntimeException::class.java) { tools.declarations() }
            }
            runtime.store.triggers.save(trigger)
            h.source.transaction { deleteMessage(MessageId(h.reference.messageId)) }
            runtime.store.triggers.save(trigger.copy(meta = trigger.meta.toMutableMap().apply { remove("attachments") }))
            assertThrows(RuntimeException::class.java) { tools.declarations() }
        }
    }

    @Test fun pureTextHandoffKeepsRestorableEvidenceAfterChatClear() {
        Fixture().use { h ->
            val runtime = h.open()
            val received = h.submit(runtime)
            h.orchestrationTool = AcceptRoute(received.triggerId)
            val main = h.openedHost.modelHost(runtime).tools(h.main(runtime), CancelSignal())
            val decision = JSONObject().put("trigger_id", received.triggerId).put("kind", "accept")
                .put("title", "Plain task").put("worktree_name", "ticket").put("acknowledgement", "好")
            val result = main.execute(ToolCall("route", "orchestrator_route",
                JSONObject().put("decisions", JSONArray().put(decision)).toString()), "route-execution", "route-request")
            assertTrue(result.text, result.succeeded)
            val saved = runtime.store.get("native-material:${received.triggerId}") as? JSONObject
            assertNotNull("handoff must leave frozen evidence", saved)
            assertEquals(0, saved!!.getJSONArray("chatAttachments").length())
            assertFalse("empty material must not create the originals directory",
                File(runtime.config.stateDirectory, "originals").exists())

            h.source.transaction { deleteMessage(MessageId(h.reference.messageId)) }
            assertNull(h.source.transaction { message(MessageId(h.reference.messageId)) })
            val worker = h.worker(runtime)
            runtime.command {
                runtime.store.tickets.save(runtime.store.tickets.get("ticket")!!.copy(
                    origin = Origin(received.triggerId, listOf(received.triggerId))))
            }.get(5, TimeUnit.SECONDS)
            assertTrue(h.openedHost.modelHost(runtime).tools(worker, CancelSignal()).declarations().isNotEmpty())
            trace("frozen-empty-handoff", listOf("FM06" to "Handoff", "FM07" to "Ready"),
                JSONObject().put("handoffSnapshotSaved", true).put("sourceMissing", true)
                    .put("workerRestored", true).put("chatAttachmentsEmpty", true))

            runtime.store.set("native-material:${received.triggerId}", JSONObject(saved.toString()).put("messageId", "other"))
            assertThrows(RuntimeException::class.java) {
                h.openedHost.modelHost(runtime).tools(worker, CancelSignal()).declarations()
            }
        }
    }

    @Test fun frozenChatMaterialRemainsUsableAfterItsOriginalMessageIsCleared() {
        Fixture().use { h->
            val bytes="Previously frozen attachment".toByteArray()
            val attachment=h.source.transaction {
                val hash=putBlob(bytes.inputStream())
                val value=AttachmentRef(AttachmentId("frozen-attachment"),"frozen.txt","text/plain",hash)
                put(PersonalMessage(MessageId(h.reference.messageId),"user","Research original",123456,listOf(value)));value
            }
            val runtime=h.open();val received=h.submit(runtime)
            val info=h.worker(runtime)
            runtime.command { runtime.store.tickets.save(runtime.store.tickets.get("ticket")!!.copy(origin=Origin(received.triggerId,listOf(received.triggerId)))) }.get(5,TimeUnit.SECONDS)
            val bridge=h.host().modelHost(runtime)
            bridge.tools(info,CancelSignal()).declarations()
            assertNotNull(runtime.store.get("native-material:"+received.triggerId))
            trace("frozen-captured",listOf("FM01" to "Ready"),JSONObject().put("snapshotSaved",true))
            h.source.transaction{deleteMessage(MessageId(h.reference.messageId))}
            assertNull(h.source.transaction{message(MessageId(h.reference.messageId))})
            val relative=TaskOriginals.attachmentPath(h.reference.messageId,com.mindtravel.reduction.runtime.api.workflow.OriginAttachment(
                attachment.id.value,attachment.filename,attachment.mediaType,attachment.content.value))
            val command="set -eu; cat \"\$DSH_SUPERAGENT_INPUT/$relative\"; if printf damaged > \"\$DSH_SUPERAGENT_INPUT/$relative\" 2>/dev/null; then exit 71; fi"
            val result=bridge.tools(info,CancelSignal()).execute(ToolCall("read-frozen","shell",JSONObject().put("command",command).toString()),"read-frozen-execution","request")
            assertTrue("FM02: deleted chat must not invalidate an independently verified frozen object: "+result.text,result.succeeded)
            val output=JSONObject(result.text).getString("output")
            assertTrue(output.contains(bytes.toString(Charsets.UTF_8)))
            val inputDirectory=JSONObject(result.text).getJSONObject("input").getString("path")
            assertTrue(inputDirectory,File(inputDirectory).isAbsolute)
            assertEquals(bytes.toString(Charsets.UTF_8),File(inputDirectory,relative).readText())
            trace("frozen-cleared",listOf("FM02" to "Ready"),JSONObject().put("sourceMissing",true).put("output",output))
        }
    }
    @Test fun missingUnfrozenHistoricalMaterialDoesNotDisableMainButRefusesItsWorker() {
        Fixture().use { h->
            val runtime=h.open();val received=h.submit(runtime)
            val worker=h.worker(runtime)
            runtime.command { runtime.store.tickets.save(runtime.store.tickets.get("ticket")!!.copy(origin=Origin(received.triggerId,listOf(received.triggerId)))) }.get(5,TimeUnit.SECONDS)
            assertNull(runtime.store.get("native-material:"+received.triggerId))
            h.source.transaction{deleteMessage(MessageId(h.reference.messageId))}
            val bridge=h.host().modelHost(runtime)
            assertTrue("FM03: unrelated missing history must not disable main tools",bridge.tools(h.main(runtime),CancelSignal()).declarations().any{it.name=="read"})
            trace("unfrozen-main",listOf("FM03" to "Omitted"),JSONObject().put("sourceMissing",true).put("snapshotMissing",true).put("mainReadAvailable",true))
            assertThrows("FM04: required unfrozen material must not be invented",IllegalStateException::class.java){bridge.tools(worker,CancelSignal()).declarations()}
            trace("unfrozen-worker",listOf("FM04" to "Refused"),JSONObject().put("sourceMissing",true).put("snapshotMissing",true).put("workerRefused",true))
        }
    }
    private fun frozenFixture(h:Fixture):Triple<WorkspaceRuntime,SessionInfo,NativeSessionsHost> {
        h.source.transaction {
            val hash=putBlob("Frozen cached bytes".byteInputStream())
            put(PersonalMessage(MessageId(h.reference.messageId),"user","Research original",123456,
                listOf(AttachmentRef(AttachmentId("cache-object"),"cached.txt","text/plain",hash))))
        }
        val runtime=h.open();val received=h.submit(runtime)
        val info=h.worker(runtime)
        runtime.command{runtime.store.tickets.save(runtime.store.tickets.get("ticket")!!.copy(origin=Origin(received.triggerId,listOf(received.triggerId))))}.get(5,TimeUnit.SECONDS)
        val bridge=h.host().modelHost(runtime);bridge.tools(info,CancelSignal()).declarations()
        return Triple(runtime,info,bridge)
    }
    @Test fun frozenCacheChecksEverySourceIdentityAndTheActualObjectAfterChatClear() {
        Fixture().use { h->
            val (runtime,info,bridge)=frozenFixture(h)
            val cacheKey="native-material:"+AssistantIngress.triggerId(h.reference)
            val original=(runtime.store.get(cacheKey) as JSONObject).toString()
            val objectHash=JSONObject(original).getJSONArray("chatAttachments").getJSONObject(0).getString("sha256")
            val objectFile=File(runtime.config.stateDirectory,"originals/$objectHash")
            val bytes=objectFile.readBytes()
            h.source.transaction{deleteMessage(MessageId(h.reference.messageId))}
            assertTrue(bridge.tools(info,CancelSignal()).declarations().isNotEmpty())
            val mutations:List<Pair<String,(JSONObject)->Unit>> = listOf(
                "library" to {it.put("libraryId","another-library")},
                "workspace" to {it.put("workspaceId","another-workspace")},
                "binding" to {it.put("workspaceBinding","another-binding")},
                "trigger" to {it.put("triggerId","another-trigger")},
                "message" to {it.put("messageId","another-message")},
                "time" to {it.put("at",123457L)},
                "digest" to {it.put("textDigest","wrong-digest")},
                "attachment-id" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("id","other")},
                "attachment-name" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("name","other.txt")},
                "attachment-type" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("mediaType","application/pdf")},
                "attachment-sha" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("sha256","0".repeat(64))},
                "attachment-message" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("messageId","other")},
                "attachment-time" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("messageAt",123457L)},
                "attachment-path" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("path","../outside")},
                "attachment-size" to {it.getJSONArray("chatAttachments").getJSONObject(0).put("originalSize",bytes.size+1)},
                "attachment-count" to {it.put("chatAttachments",JSONArray())})
            for((label,mutate) in mutations) {
                runtime.store.set(cacheKey,JSONObject(original).also(mutate))
                assertThrows(label,RuntimeException::class.java){bridge.tools(info,CancelSignal()).declarations()}
                trace("frozen-tampered-$label",listOf("FM05" to "Refused"),JSONObject().put("case",label).put("sourceMissing",true).put("refused",true))
            }
            runtime.store.set(cacheKey,JSONObject(original))
            objectFile.writeBytes(ByteArray(bytes.size){0})
            assertThrows(IllegalArgumentException::class.java){bridge.tools(info,CancelSignal()).declarations()}
            trace("frozen-tampered-object-hash",listOf("FM05" to "Refused"),JSONObject().put("case","object-hash").put("refused",true))
            objectFile.writeBytes(bytes);java.nio.file.Files.delete(objectFile.toPath())
            assertThrows(IllegalArgumentException::class.java){bridge.tools(info,CancelSignal()).declarations()}
            trace("frozen-tampered-object-missing",listOf("FM05" to "Refused"),JSONObject().put("case","object-missing").put("refused",true))
            objectFile.writeBytes(bytes);h.authorized=false
            assertThrows(IllegalStateException::class.java){bridge.tools(info,CancelSignal()).declarations()}
        }
    }
    @Test fun aPresentOrRecreatedMessageStillUsesTheTrustedLiveValidationPath() {
        Fixture().use { h->
            val (_,info,bridge)=frozenFixture(h)
            val original=h.source.transaction{message(MessageId(h.reference.messageId))!!}
            h.forged=true
            assertThrows(IllegalArgumentException::class.java){bridge.tools(info,CancelSignal()).declarations()}
            h.forged=false
            val tools=bridge.tools(info,CancelSignal());tools.declarations()
            // The request text is the sender's brief; editing the saved user words changes no material identity.
            h.source.transaction{put(original.copy(content="Edited while still present"))}
            tools.declarations()
            h.source.transaction{put(original);deleteMessage(original.id)}
            assertTrue(tools.declarations().isNotEmpty())
            h.source.transaction{putBlob("Frozen cached bytes".byteInputStream());put(original.copy(at=original.at+1))}
            assertThrows(IllegalArgumentException::class.java){tools.declarations()}
            trace("frozen-present-mismatch",listOf("FM05" to "Refused"),JSONObject().put("liveAuthorizationChecked",true).put("changedWordsAccepted",true).put("recreatedSourceRefused",true))
        }
    }
    @Test fun frozenMaterialTriggerMustCarryATopicThisMessageMayUse() {
        Fixture().use { h->
            val (runtime,info,bridge)=frozenFixture(h)
            h.source.transaction{deleteMessage(MessageId(h.reference.messageId))}
            val unrelated=ThreadRef(AssistantIngress.SOURCE,"assistant-thread-unrelated")
            runtime.command {
                val trigger=runtime.store.triggers.get(AssistantIngress.triggerId(h.reference))!!
                runtime.store.triggers.save(trigger.copy(threads=listOf(unrelated),channel=trigger.channel!!.copy(thread=unrelated.id)))
            }.get(5,TimeUnit.SECONDS)
            val failure=assertThrows(RuntimeException::class.java){bridge.tools(info,CancelSignal()).declarations()}
            assertTrue(failure.stackTraceToString(),
                generateSequence(failure as Throwable?){it.cause}.any{it.message?.contains("Frozen material Trigger identity mismatch")==true})
            trace("frozen-trigger-unrelated",listOf("FM05" to "Refused"),JSONObject().put("unrelatedTopic",unrelated.id))
        }
    }
    private fun retopic(runtime:WorkspaceRuntime,reference:AssistantMessageRef,threadId:String) {
        runtime.command {
            val trigger=runtime.store.triggers.get(AssistantIngress.triggerId(reference))!!
            runtime.store.triggers.save(trigger.copy(threads=listOf(ThreadRef(AssistantIngress.SOURCE,threadId)),
                channel=trigger.channel!!.copy(thread=threadId)))
        }.get(5,TimeUnit.SECONDS)
    }
    @Test fun frozenMaterialTriggerAcceptsItsOwnAndLegacyTopics() {
        Fixture().use { h->
            val (runtime,info,bridge)=frozenFixture(h)
            h.source.transaction{deleteMessage(MessageId(h.reference.messageId))}
            retopic(runtime,h.reference,AssistantIngress.thread(h.reference).id)
            assertTrue(bridge.tools(info,CancelSignal()).declarations().isNotEmpty())
            retopic(runtime,h.reference,AssistantIngress.legacyThread(h.reference).id)
            assertTrue(bridge.tools(info,CancelSignal()).declarations().isNotEmpty())
            trace("frozen-trigger-accepted-topics",listOf("FM02" to "Ready"),JSONObject().put("topics",
                JSONArray(listOf(AssistantIngress.thread(h.reference).id,AssistantIngress.legacyThread(h.reference).id))))
        }
    }
    private fun ticketOfSessionForTest(runtime:WorkspaceRuntime,info:SessionInfo)=
        com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketOfSession(info.id)?.let(runtime.store.tickets::get)
    private fun snapshotEvidence(name:String,evidence:JSONObject) {
        System.getProperty("superagentDesktopHostEvidence")?.let { path->
            File(path).mkdirs()
            File(path,"snapshot-$name.json").writeText(evidence.toString(2))
        }
    }
    private fun trace(name:String,edges:List<Pair<String,String>>,evidence:JSONObject) {
        System.getProperty("superagentDesktopHostEvidence")?.let { path->
            val output=File(path).apply{mkdirs()}
            File(output,"$name.json").writeText(JSONObject().put("trace",JSONArray(edges.map{JSONObject().put("event",it.first).put("state",it.second)})).put("evidence",evidence).toString(2))
        }
    }
}
