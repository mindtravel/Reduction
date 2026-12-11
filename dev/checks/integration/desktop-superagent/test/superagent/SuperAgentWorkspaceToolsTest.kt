package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceToolFactory
import com.mindtravel.reduction.runtime.tool.ToolBinding
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange
import com.mindtravel.reduction.plugin.harness.superagent.core.key

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy

import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot
import com.mindtravel.reduction.runtime.tool.ToolMaterials
import com.mindtravel.reduction.runtime.tool.ToolInvocation
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentWorkspaceTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.*

/** Real native tool implementations and isolated personal SQLite; no legacy task store. */
class SuperAgentWorkspaceToolsTest {
    @get:Rule val directory=TemporaryFolder()
    private inner class Fixture(writable:Boolean=true, names:Set<String>?=null, denied:Set<String> = emptySet()) {
        val workspace=directory.newFolder("workspace")
        val state=directory.newFolder("state")
        val execution=File(state,"execution").apply{mkdirs()}
        val cancellation=CancelSignal()
        var settings=AppSettings(agentDirectories=listOf(AgentDirectory(workspace.absolutePath,writable,projectId="personal")))
        var grant=WorkspaceGrant(personal=true,card=setOf("read","edit","deliver"),cardNames=names,denyTools=denied)
        val library=File(state,"personal.sqlite3")
        val receiptDb=JdbcLedger(File(state,"tool-receipts.sqlite3")).also { db->db.transaction { it.execute("CREATE TABLE receipt(id TEXT PRIMARY KEY,tool TEXT NOT NULL,status TEXT NOT NULL,result TEXT NOT NULL,pictures TEXT NOT NULL)") } }
        val cards=CardRepository(PersonalStore(JdbcLedger(library)),File(state,"cache"))
        val outcomes=mutableListOf<Triple<ToolInvocation,ToolExecution,List<ToolCardSnapshot>>>()
        var outcomeFailure:RuntimeException?=null
        private val toolState = File(state, "tools")
        private val factory = workspaceToolFactory(DesktopRuntime.company, { settings }, cards,
            CardFiles(DesktopRuntime.company, cards, File(state,"exports")), CardSources(File(state,"mounts.json"))) { _, _ -> }
        val tools = SuperAgentWorkspaceTools(factory.create(ToolBinding(
            project = "personal", workspace = requireNotNull(WorkspaceAccess.read("personal", settings, DesktopRuntime.company::localPath)),
            executionDirectory = execution, stateDirectory = toolState, materials = ToolMaterials(File(state, "objects"), JSONObject()),
            signal = cancellation, grants = { grant },
            // As in production, the caller refuses once the workspace is no longer bound or the run was cancelled.
            checkActive = {
                cancellation.ensureActive()
                checkNotNull(WorkspaceAccess.read("personal", settings, DesktopRuntime.company::localPath)) { "Workspace binding changed" }
            }, authorize = { _, _ -> },
            nestedExecutionId = { parent, ordinal -> key("nested-card", parent.executionId, ordinal.toString()) },
            operationId = { invocation, _ -> key("superagent-card-operation", invocation.executionId) },
            freezeCard = { id, card ->
                ToolCardSnapshot(id, card.title, card.hash, WorkspaceCardExchange.freezeDelivery(toolState, card.toCard(), card.openOriginal))
            },
            recordOutcome = { call, result ->
                outcomeFailure?.let { throw it }
                val media = org.json.JSONArray(result.pictures.map { JSONObject().put("name",it.name).put("mediaType",it.mediaType).put("base64",it.base64) })
                val saved = result.execution
                receiptDb.transaction { it.execute("INSERT INTO receipt VALUES(?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET result=excluded.result,status=excluded.status,pictures=excluded.pictures",
                    call.executionId, call.tool, saved.status.name, saved.text, media.toString()) }
                outcomes.add(Triple(call,saved,result.snapshots))
            }, protectedRoots = listOf(state)
        )))
        fun call(tool:String,args:JSONObject,executionId:String="execution-"+outcomes.size)=tools.execute(ToolCall("call-"+executionId,tool,args.toString()),executionId,"request")
        fun card(name:String,operation:JSONObject,id:String="execution-"+outcomes.size)=call("card",JSONObject().put("card",name).put("do",operation),id)
        fun reopen()=CardRepository(PersonalStore(JdbcLedger(library)),File(state,"reopened"))
        fun receipts()=receiptDb.transaction { it.rows("SELECT id,tool,status,result FROM receipt ORDER BY rowid") }
    }
    @Test fun reportToolsRemainAvailableWhenShellIsDenied() {
        val h = Fixture(denied = setOf("shell", "bash"))
        val names = h.tools.declarations().map { it.name }
        // A tool this workspace may not call is not shown to the model at all.
        assertFalse("shell" in names)
        assertTrue(names.containsAll(listOf("read", "card", "search_cards", "read_card", "arxiv_pdf",
            "alphaxiv_discover", "organize_cards")))
        val unavailable = h.call("arxiv_pdf", JSONObject().put("id", "2401.12345"))
        assertFalse(unavailable.succeeded)
        assertEquals("unavailable", unavailable.errorCode)
        assertTrue(h.call("read", JSONObject()).succeeded)
        assertTrue(h.card("Research/Report", JSONObject().put("create", "<p>Reviewed public evidence.</p>")).succeeded)
        assertFalse(h.call("shell", JSONObject().put("command", "echo denied")).succeeded)
        assertTrue(h.receipts().any { it[1] == "card" })
    }

    @Test fun readsTheActualWorkspaceFileWithSourceDigest() {
        val h=Fixture();File(h.workspace,"paper.md").writeText("# Paper\nActual evidence 🔬")
        val listing=h.call("read",JSONObject())
        assertTrue(listing.text,listing.succeeded)
        assertTrue(JSONObject(listing.text).getString("ref").startsWith(WorkspaceSourcePages.ROOT + "/version/"))
        val obsolete = h.call("read", JSONObject().put("ref", "workspace/overview"))
        assertFalse(obsolete.succeeded)
        val entries=JSONObject(listing.text).getJSONArray("entries")
        val reference=(0 until entries.length()).map{entries.getJSONObject(it)}.single{it.getString("name")=="paper.md"}.getString("ref")
        val result=h.call("read",JSONObject().put("ref",reference))
        assertTrue(result.text,result.succeeded)
        assertTrue(result.text.contains("Actual evidence"))
        assertEquals("source",h.outcomes.last().second.receipts.single().kind)
        assertEquals(result.text,h.receipts().last()[3])
        trace("read",listOf("ST01" to "Authorized","ST03" to "Returned"),JSONObject().put("sourceReadBack",File(h.workspace,"paper.md").readText())
            .put("receiptStatus",h.receipts().last()[2]).put("receiptText",h.receipts().last()[3]))
    }

    @Test fun selectedFilesRequireArchivedBytesEvenWhenInlineTextHasTheMatchingDigest() {
        val h = Fixture()
        val source = File(h.workspace, "selected.txt").apply { writeText("original bytes") }
        val objectDirectory = File(h.state, "objects")
        val originals = TaskOriginals(objectDirectory, h.execution)
        val selected = TaskOriginals.captureInput(objectDirectory, source.name, source)
        val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal", h.workspace, { h.settings }, CardSources(File(h.state, "mounts.json")),
            listOf(h.state), permissions = { h.grant })
        fun copy(row: JSONObject, destination: File) {
            val snapshot = JSONObject().put("sources", org.json.JSONArray().put(row))
            WorkspaceShellInputs(h.workspace, policy, originals, snapshot).copyTo(destination.toPath(), policy::requireBinding)
        }
        val inlineOnly = JSONObject(selected.toString()).apply { remove("originalSize") }
        val first = directory.newFolder("inline-only")
        assertThrows(IllegalArgumentException::class.java) { copy(inlineOnly, first) }
        assertTrue(first.list().orEmpty().isEmpty())

        source.writeText("changed after archiving")
        val frozen = directory.newFolder("frozen")
        copy(selected, frozen)
        assertEquals("original bytes", File(frozen, source.name).readText())
        assertTrue(File(objectDirectory, selected.getString("sha256")).delete())
        val missing = directory.newFolder("missing-object")
        assertThrows(IllegalArgumentException::class.java) { copy(selected, missing) }
        assertTrue(missing.list().orEmpty().isEmpty())
    }
    @Test fun creatingAndReplacingACardUsesTheActualLibraryAndFrozenSnapshots() {
        val h=Fixture()
        val created=h.card("Research/Result",JSONObject().put("create","<p>First result</p>"))
        assertTrue(created.text,created.succeeded)
        val id=JSONObject(created.text).getString("id")
        assertTrue(h.reopen().document(id)!!.contains("First result"))
        val snapshot=h.outcomes.single().third.single()
        assertEquals(id,snapshot.id);assertEquals(64,snapshot.sha256.length);assertEquals(64,snapshot.packageRevision.length)
        val source=h.card(id,JSONObject().put("source",true))
        assertTrue(source.text,source.succeeded)
        val replaced=h.card(id,JSONObject().put("replace","<p>Updated result</p>").put("revision",JSONObject(source.text).getString("revision")))
        assertTrue(replaced.text,replaced.succeeded)
        assertTrue(h.reopen().document(id)!!.contains("Updated result"))
        assertEquals(2,h.outcomes.sumOf{it.third.size})
    }
    @Test fun pdfPicturesArePersistedInTheOutcomeBeforeReturningToTheModel() {
        val h=Fixture();val file=File(h.workspace,"paper.pdf")
        org.apache.pdfbox.pdmodel.PDDocument().use { document->
            document.addPage(org.apache.pdfbox.pdmodel.PDPage());document.save(file)
        }
        val result=h.call("read",JSONObject().put("ref","workspace/source/path/paper.pdf").put("page",1))
        assertTrue(result.text,result.succeeded);assertEquals(1,result.pictures.size)
        val persisted=h.receiptDb.transaction { it.rows("SELECT pictures FROM receipt").single().single() }
        val picture=org.json.JSONArray(persisted).getJSONObject(0)
        assertEquals(result.pictures.single().base64,picture.getString("base64"))
        assertEquals(result.pictures.single().mediaType,picture.getString("mediaType"))
        assertTrue(java.util.Base64.getDecoder().decode(picture.getString("base64")).size>100)
    }
    @Test fun namedAuthorizationDeniesBeforeReadingOrWritingAnotherCard() {
        val h=Fixture(names=setOf("Allowed"));h.cards.create("Private","<p>Secret</p>")
        val result=h.card("Private",JSONObject().put("source",true))
        assertFalse(result.succeeded);assertEquals("permission",result.errorCode);assertFalse(result.text.contains("Secret"))
        val created=h.card("Other",JSONObject().put("create","<p>No</p>"))
        assertFalse(created.succeeded);assertNull(h.reopen().document("Other"))
    }
    @Test fun liveRevocationAppliesToTheAlreadyBoundToolDirectory() {
        val h=Fixture();h.cards.create("Card","<p>Kept</p>")
        assertTrue(h.tools.declarations().any{it.name=="card"})
        h.grant=h.grant.copy(denyTools=setOf("card"))
        // Revoked while bound: it leaves the declarations, and a call already on its way is still refused.
        assertFalse(h.tools.declarations().any{it.name=="card"})
        val result=h.card("Card",JSONObject().put("source",true))
        assertFalse(result.succeeded);assertEquals("permission",result.errorCode)
        trace("revoked",listOf("ST02" to "Refused"),JSONObject().put("deniedTools",org.json.JSONArray(h.grant.denyTools))
            .put("receiptStatus",h.receipts().single()[2]).put("cardReadBack",h.reopen().document("Card")))
    }
    @Test fun bindingChangeAndCancellationRefuseBeforeToolDispatch() {
        val h=Fixture();h.settings=h.settings.copy(agentDirectories=emptyList())
        assertThrows(RuntimeException::class.java){h.card("New",JSONObject().put("create","<p>No</p>"))}
        assertTrue(h.outcomes.isEmpty());assertNull(h.cards.document("New"))
        h.settings=h.settings.copy(agentDirectories=listOf(AgentDirectory(h.workspace.path,true,projectId="personal")))
        h.cancellation.cancel()
        assertThrows(CancellationException::class.java){h.call("shell",JSONObject().put("command","touch /work/no"))}
        assertFalse(File(h.execution,"no").exists())
    }
    @Test fun lifecycleReplayUsesTheSameRealOperationReceipt() {
        val h=Fixture();val card=h.cards.create("Original","<p>Preserve</p>")
        val source=h.card(card.value,JSONObject().put("source",true))
        val action=JSONObject().put("action","card.move").put("to","Moved").put("revision",JSONObject(source.text).getString("lifecycleRevision"))
        val first=h.card(card.value,action,"move-stable")
        assertTrue(first.text,first.succeeded)
        val second=h.card(card.value,action,"move-stable")
        assertTrue(second.text,second.succeeded)
        assertEquals(h.outcomes[h.outcomes.size-2].second.receipts.single().revision,h.outcomes.last().second.receipts.single().revision)
        assertEquals("Moved",h.reopen().resolve(card.value)!!.title)
        assertNull(h.cards.document("Original"))
    }
    @Test fun formalPromptsStayReadOnlyAndTraversalIsRefused() {
        val h=Fixture();val id=h.cards.create("提示词/工作流/plan","<p>Formal</p>")
        val source=h.card(id.value,JSONObject().put("source",true))
        val result=h.card(id.value,JSONObject().put("replace","<p>Changed</p>").put("revision",JSONObject(source.text).getString("revision")))
        assertFalse(result.succeeded);assertTrue(h.reopen().document(id.value)!!.contains("Formal"))
        val forbidden=h.call("read",JSONObject().put("ref","workspace/source/path/../state/personal.sqlite3"))
        assertFalse(forbidden.succeeded)
        val hidden=File(h.state,"private.txt").apply{writeText("PRIVATE-SENTINEL")}
        Files.createSymbolicLink(File(h.workspace,"linked.txt").toPath(),hidden.toPath())
        val linked=h.call("read",JSONObject().put("ref","workspace/source/path/linked.txt"))
        assertFalse(linked.succeeded);assertFalse(linked.text.contains("PRIVATE-SENTINEL"))
    }
    @Test fun cardAuthorizationReadingAMissingFileReturnsAFailedResultWithoutWriting() {
        val h = Fixture()
        val missing = File(h.workspace, "_test.md")
        val result = h.card("Research/Missing", JSONObject().put("attach", missing.absolutePath))
        assertFalse(result.text, result.succeeded)
        assertEquals("not_found", result.errorCode)
        assertTrue(result.text, result.text.contains("_test.md") || result.text.contains("不可读") || result.text.contains("已移动"))
        assertNull(h.reopen().document("Research/Missing"))
        assertTrue("A rejected authorization must not dispatch the tool", h.outcomes.all { it.second.status == ToolExecution.Status.FAILED })
    }

    @Test fun aMissingFileFailureReachesTheModelAsAToolResultAndTheTurnContinues() {
        val h = Fixture()
        val inbox = SessionInbox(JdbcSqliteDatabase(File(h.state, "session.sqlite")))
        val control = Executors.newSingleThreadExecutor()
        val requests = CopyOnWriteArrayList<ModelInput>()
        val errors = LinkedBlockingQueue<Throwable>()
        val info = SessionInfo("worker-missing-file", h.workspace.path, "Read a missing file", SessionRole.worker)
        val missing = File(h.workspace, "_test.md")
        val callId = "call-missing"
        val host = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession = object : ModelSession {
                override val binding = ModelBinding("fixture", "fixture", "fixture")
                override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.AUTO)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    if (input.messages.none { it.role == Role.TOOL }) {
                        emit(ChatStreamEvent.ToolCallDelta(0, callId, "card",
                            JSONObject().put("card", "Research/Missing").put("do", JSONObject().put("attach", missing.absolutePath)).toString()))
                        emit(ChatStreamEvent.Finished("tool_calls"))
                    } else {
                        emit(ChatStreamEvent.Content("read the failure"))
                        emit(ChatStreamEvent.Finished("stop"))
                    }
                    emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
            override fun tools(info: SessionInfo, cancellation: CancelSignal) = h.tools
            override fun systemPrompt(info: SessionInfo) = "Use the workspace tools."
            override fun checkActive(info: SessionInfo) {}
            override fun modelRequest(info: SessionInfo, input: ModelInput) { requests.add(input) }
        }
        val sessions = NativeSessions(inbox, host, control)
        val subscription = sessions.subscribe(object : NativeSessionListener {
            override fun error(sessionId: String, failure: Throwable) { errors.add(failure) }
        })
        try {
            sessions.ensure(info).get(8, TimeUnit.SECONDS)
            sessions.prompt(info.id, "request-1", "Read the missing file", DeliveryMode.Queue).get(8, TimeUnit.SECONDS)
            sessions.whenIdle(info.id).get(8, TimeUnit.SECONDS)
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(2, requests.size)
            val receipt = requests[1].messages.last { it.role == Role.TOOL }
            assertEquals(callId, receipt.toolCallId)
            assertTrue(receipt.content.orEmpty(), receipt.content.orEmpty().contains(ModelText.text("runtime/tool/failure/prefix")))
            assertTrue(receipt.content.orEmpty(), receipt.content.orEmpty().contains("_test.md"))
            assertEquals("read the failure", sessions.lastAssistantText(info.id))
            assertNull(h.reopen().document("Research/Missing"))
            assertTrue("A rejected authorization must not dispatch the tool", h.outcomes.all { it.second.status == ToolExecution.Status.FAILED })
        } finally {
            subscription.close()
            sessions.close()
            control.shutdown()
            check(control.awaitTermination(8, TimeUnit.SECONDS))
            inbox.close()
        }
    }

    @Test fun receiptSinkFailureDoesNotReturnFalseToolSuccess() {
        val h=Fixture();h.outcomeFailure=IllegalStateException("receipt unavailable")
        assertThrows(IllegalStateException::class.java){h.card("Written",JSONObject().put("create","<p>Committed</p>"))}
        assertTrue(h.reopen().document("Written")!!.contains("Committed"))
        assertTrue(h.outcomes.isEmpty()) // caller must treat the already-dispatched effect as uncertain
    }
    @Test fun legacyTaskStateCannotEnterTheMaterialAdapter() {
        assertThrows(IllegalArgumentException::class.java){ToolMaterials(directory.root,JSONObject().put("epoch",4))}
        assertThrows(IllegalArgumentException::class.java){ToolMaterials(directory.root,JSONObject().put("nodes",org.json.JSONArray()))}
    }
    @Test fun shellActuallyWritesItsWorkingFileAndReadOnlyWorkspaceStaysUnchanged() {
        val h=Fixture(writable=false);File(h.workspace,"source.txt").writeText("original")
        val result=h.call("shell",JSONObject().put("command","cat /workspace/source.txt > /work/result.txt; printf done"))
        assertTrue(result.text,result.succeeded);assertEquals("original",File(h.execution,"result.txt").readText())
        val denied=h.call("shell",JSONObject().put("command","printf changed > /workspace/source.txt"))
        assertFalse(denied.text,denied.succeeded);assertEquals("original",File(h.workspace,"source.txt").readText())
    }
    @Test fun shellCardCliCallsTheSameAuthorizedCardTool() {
        val h=Fixture();h.cards.create("Paper","<p>Native CLI</p>")
        val result=h.call("shell",JSONObject().put("command","reduction card read Paper"))
        assertTrue(result.text,result.succeeded);assertTrue(result.text.contains("Native CLI"))
        assertEquals(listOf("card","shell"),h.outcomes.map{it.first.tool})
        assertEquals("card_reference",h.outcomes.first().second.receipts.single().kind)
    }
    @Test fun cancellingShellWaitsForItsProcessAndPreventsLateFileEffects() {
        val h=Fixture();val pool=Executors.newSingleThreadExecutor()
        try {
            val running=pool.submit<HarnessToolResult>{h.call("shell",JSONObject().put("command","printf started > /work/started; sleep 20; printf late > /work/late"))}
            val started=File(h.execution,"started");val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
            while(!started.exists()&&System.nanoTime()<deadline&&!running.isDone)Thread.sleep(25)
            assertTrue("Actual shell did not start",started.exists())
            val processes=ProcessHandle.current().descendants().use { it.toList() }.filter{it.isAlive}
            assertTrue("Actual Shell supervisor was not observable",processes.isNotEmpty())
            h.cancellation.cancel()
            try {running.get(5,TimeUnit.SECONDS);fail("Cancelled shell returned success")}catch(e:ExecutionException){assertTrue(e.cause is CancellationException)}
            assertFalse(File(h.execution,"late").exists())
            val exitDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
            while(processes.any{it.isAlive}&&System.nanoTime()<exitDeadline)Thread.sleep(25)
            assertTrue("Cancellation returned while a Shell process remained alive",processes.none{it.isAlive})
            trace("cancelled-shell",listOf("ST01" to "Authorized","ST04" to "Refused"),JSONObject()
                .put("startedFile",started.readText()).put("cancelled",h.cancellation.isCancelled)
                .put("futureFinished",running.isDone).put("lateFileExists",File(h.execution,"late").exists())
                .put("observedPids",org.json.JSONArray(processes.map{it.pid()})).put("allObservedProcessesExited",processes.none{it.isAlive}))
        } finally {h.cancellation.cancel();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS))}
    }
    @Test fun legacyWorkspaceBashKeepsItsDefaultShellSubdirectory() {
        val h=Fixture();val legacy=File(h.state,"legacy").apply{mkdirs()}
        val mounts=CardSources(File(h.state,"legacy-mounts.json"))
        val policy=WorkspaceCardPolicy(DesktopRuntime.company, "personal",h.workspace,{h.settings},mounts,listOf(h.state),permissions={h.grant})
        val inputs=WorkspaceShellInputs(h.workspace,policy,TaskOriginals(File(h.state,"legacy-objects"),legacy),JSONObject())
        val shell=WorkspaceFileToolProvider.shell(DesktopRuntime.company, h.cancellation,{policy.requireBinding()},listOf(h.state,h.workspace),legacy,inputs,{false},
            { _,_->error("No card CLI in this legacy Shell fixture") })
        val result=shell.executeWithOutcome(JSONObject().put("command","printf legacy > legacy.txt").toString())
        assertEquals(result.text,ToolExecution.Status.SUCCEEDED,result.status)
        assertEquals("legacy",File(legacy,"shell/legacy.txt").readText())
        assertFalse(File(legacy,"legacy.txt").exists())
        assertEquals("/work",JSONObject(result.text).getString("cwd"))
    }
    private fun trace(name:String,edges:List<Pair<String,String>>,proof:JSONObject) {
        System.getProperty("superagentToolsEvidence")?.let { path->
            val root=File(path).apply{mkdirs()}
            File(root,"$name.json").writeText(JSONObject().put("scenario",name).put("trace",org.json.JSONArray(edges.map{(event,state)->
                JSONObject().put("event",event).put("state",state).put("proof",JSONObject(proof.toString()))
            })).toString(2))
        }
    }
}

