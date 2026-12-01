package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.*
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.harness.loop.HarnessToolResult
import com.mindtravel.reduction.model.chat.ToolCall
import com.mindtravel.reduction.personal.PersonalStore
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
    private inner class Fixture(writable:Boolean=true, names:Set<String>?=null) {
        val workspace=directory.newFolder("workspace")
        val state=directory.newFolder("state")
        val execution=File(state,"execution").apply{mkdirs()}
        val cancellation=CancelSignal()
        var settings=AppSettings(agentDirectories=listOf(AgentDirectory(workspace.absolutePath,writable,projectId="personal")))
        var grant=WorkspaceGrant(personal=true,card=setOf("read","edit","deliver"),cardNames=names,usePersonalCards=true)
        val library=File(state,"personal.sqlite3")
        val receiptDb=JdbcLedger(File(state,"tool-receipts.sqlite3")).also { db->db.transaction { it.execute("CREATE TABLE receipt(id TEXT PRIMARY KEY,tool TEXT NOT NULL,status TEXT NOT NULL,result TEXT NOT NULL,pictures TEXT NOT NULL)") } }
        val cards=CardRepository(PersonalStore(JdbcLedger(library)),File(state,"cache"))
        val outcomes=mutableListOf<Triple<SuperAgentToolInvocation,ToolExecution,List<SuperAgentCardSnapshot>>>()
        var outcomeFailure:RuntimeException?=null
        val tools=SuperAgentWorkspaceTools("personal",workspace,execution,{settings},{grant},cancellation,{},cards,
            CardFiles(cards,File(state,"exports")),CardSources(File(state,"mounts.json")),listOf(state),
            SuperAgentShellMaterials(File(state,"objects"),JSONObject()),
            {call,result,snapshots,pictures->
                outcomeFailure?.let{throw it}
                val media=org.json.JSONArray(pictures.map { JSONObject().put("name",it.name).put("mediaType",it.mediaType).put("base64",it.base64) })
                receiptDb.transaction { it.execute("INSERT INTO receipt VALUES(?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET result=excluded.result,status=excluded.status,pictures=excluded.pictures",call.executionId,call.tool,result.status.name,result.text,media.toString()) }
                outcomes.add(Triple(call,result,snapshots))
            })
        fun call(tool:String,args:JSONObject,executionId:String="execution-"+outcomes.size)=tools.execute(ToolCall("call-"+executionId,tool,args.toString()),executionId,"request")
        fun card(name:String,operation:JSONObject,id:String="execution-"+outcomes.size)=call("card",JSONObject().put("card",name).put("do",operation),id)
        fun reopen()=CardRepository(PersonalStore(JdbcLedger(library)),File(state,"reopened"))
        fun receipts()=receiptDb.transaction { it.rows("SELECT id,tool,status,result FROM receipt ORDER BY rowid") }
    }
    @Test fun readsTheActualWorkspaceFileWithSourceDigest() {
        val h=Fixture();File(h.workspace,"paper.md").writeText("# Paper\nActual evidence 🔬")
        val listing=h.call("read",JSONObject())
        assertTrue(listing.text,listing.succeeded)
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
    @Test fun receiptSinkFailureDoesNotReturnFalseToolSuccess() {
        val h=Fixture();h.outcomeFailure=IllegalStateException("receipt unavailable")
        assertThrows(IllegalStateException::class.java){h.card("Written",JSONObject().put("create","<p>Committed</p>"))}
        assertTrue(h.reopen().document("Written")!!.contains("Committed"))
        assertTrue(h.outcomes.isEmpty()) // caller must treat the already-dispatched effect as uncertain
    }
    @Test fun legacyTaskStateCannotEnterTheMaterialAdapter() {
        assertThrows(IllegalArgumentException::class.java){SuperAgentShellMaterials(directory.root,JSONObject().put("epoch",4))}
        assertThrows(IllegalArgumentException::class.java){SuperAgentShellMaterials(directory.root,JSONObject().put("nodes",org.json.JSONArray()))}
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
        val policy=WorkspaceCardPolicy("personal",h.workspace,{h.settings},mounts,listOf(h.state),{h.grant})
        val inputs=WorkspaceShellInputs(h.workspace,policy,TaskOriginals(File(h.state,"legacy-objects"),legacy),JSONObject())
        val shell=WorkspaceBash(h.cancellation,{policy.requireBinding()},listOf(h.state,h.workspace),legacy,inputs,{false},
            ReductionCardCli { _,_->error("No card CLI in this legacy Shell fixture") })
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

