package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.checks.phonecontrol.PhoneTaskControlDesktop
import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.Assessor
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineOptions
import com.mindtravel.reduction.plugin.harness.superagent.core.GateResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outbox
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.Executor
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Android controller -> actual sealed exchange -> desktop endpoint -> real Engine and SQLite. */
class PhoneTaskAuthorityTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun controlsReachTheActualEngineAndPersistOnlyTheSelectedWorkspace() {
        for (action in listOf("cancel","retry","resume")) Fixture(temporary.newFolder()).use { f ->
            val before=f.snapshot(); val value=f.control.readTasks(action,f.args()) as JSONObject
            val after=f.snapshot()
            assertTrue(value.getBoolean("ok")); assertEquals(1,f.mutations)
            assertEquals(before.getJSONObject("replacement").toString(),after.getJSONObject("replacement").toString())
            if(action=="cancel")assertEquals("human",after.getJSONObject("selected").getJSONObject("ended").getString("by"))
            else assertEquals(2,after.getJSONObject("selected").getJSONArray("assignments").length())
            f.trace("control-$action","PT02","PT05","PT07",before=before,after=after,value=value)
        }
    }
    @Test fun queuedControlsRejectRevocationRegrantLibraryScopeAndAccessChangesWithoutHoldingPeerLock() {
        for (action in listOf("cancel","retry","resume")) for(change in listOf("revoke","regrant","library","scope","access")) Fixture(temporary.newFolder()).use { f ->
            val before=f.snapshot()
            val failure=f.held(action,after=false) { f.change(change) }
            val after=f.snapshot()
            f.trace("queued-$action-$change","PT02","PT06",before=before,after=after,failure=failure)
            assertNotNull("$action/$change",failure);assertEquals(0,f.mutations)
            assertTrue(before.similar(after));assertFalse(f.lastReply.toString().contains("PRIVATE"))
        }
    }
    @Test fun readsWaitWithoutPeerLockAndDropResultsWhenAuthorityChanges() {
        for (timing in listOf(false,true)) for(change in listOf("revoke","regrant","library","scope","access")) Fixture(temporary.newFolder()).use { f ->
            val before=f.snapshot();val failure=f.held("tasks",timing) {f.change(change)}
            f.trace("read-$timing-$change","PT01","PT08",before=before,after=f.snapshot(),failure=failure)
            assertNotNull("$timing/$change",failure);assertEquals(0,f.mutations)
            assertTrue(before.similar(f.snapshot()));assertFalse(f.lastReply.toString().contains("PRIVATE"))
        }
    }
    @Test fun lateControlReceiptIsWithheldWhileTheActualCommitRemainsRecorded() {
        for (action in listOf("cancel","retry","resume")) for(change in listOf("revoke","library","scope")) Fixture(temporary.newFolder()).use { f ->
            val before=f.snapshot();val failure=f.held(action,after=true) {f.change(change)}
            f.trace("late-$action-$change","PT02","PT05","PT09",before=before,after=f.snapshot(),failure=failure)
            assertNotNull(failure);assertEquals(1,f.mutations)
            assertFalse(before.similar(f.snapshot()));assertTrue(f.lastReply.has("error"))
        }
    }
    @Test fun aCurrentReadReturnsActualStoredDataAndNoMutation() = Fixture(temporary.newFolder()).use { f ->
        val before=f.snapshot();val value=f.control.readTasks("tasks",f.args()) as JSONObject
        assertEquals(f.selected.id,value.getJSONObject("ticket").getString("id"))
        assertEquals("PRIVATE-selected",value.getJSONObject("ticket").getString("title"))
        assertEquals(0,f.mutations);assertTrue(before.similar(f.snapshot()))
        f.trace("read-current","PT01","PT04",before=before,after=f.snapshot(),value=value)
    }
    @Test fun missingControlBindingWrongScopeAndUnknownActionsCannotFallBackToTaskView() {
        Fixture(temporary.newFolder(),hasControl=false).use { f ->
            val before=f.snapshot();val failure=runCatching {f.control.readTasks("cancel",f.args())}.exceptionOrNull()
            f.trace("missing-control","PT03",before=before,after=f.snapshot(),failure=failure)
            assertNotNull(failure);assertEquals(0,f.views);assertTrue(before.similar(f.snapshot()))
        }
        Fixture(temporary.newFolder()).use { f ->
            val before=f.snapshot()
            for(args in listOf(f.args().put("scope","wrong"),f.args().put("project","foreign"))) {
                val failure=runCatching {f.control.readTasks("retry",args)}.exceptionOrNull()
                assertNotNull(failure);assertEquals(0,f.mutations)
            }
            val calls=f.packets.size
            assertNotNull(runCatching {f.control.readTasks("open-folder",f.args())}.exceptionOrNull())
            assertNotNull(runCatching {f.control.readTasks("register-question",f.args())}.exceptionOrNull())
            assertEquals(calls,f.packets.size);assertTrue(before.similar(f.snapshot()))
        }
    }
    @Test fun resumeDoesNotReopenAHumanStoppedTicket() = Fixture(temporary.newFolder()).use { f ->
        f.control.readTasks("cancel",f.args());val before=f.snapshot()
        val failure=runCatching {f.control.readTasks("resume",f.args())}.exceptionOrNull()
        assertNotNull(failure);assertTrue(before.similar(f.snapshot()));assertEquals(1,f.mutations)
        f.trace("engine-refused","PT02","PT10",before=before,after=f.snapshot(),failure=failure)
    }
    @Test fun aSamePeerReconnectCannotReleaseAnOldReadOrControlReceipt() {
        for(action in listOf("tasks","retry"))Fixture(temporary.newFolder()).use { f ->
            f.afterReply={f.generation++}
            val before=f.snapshot();val failure=runCatching {f.control.readTasks(action,f.args())}.exceptionOrNull()
            f.trace("generation-$action",if(action=="tasks")"PT01" else "PT02",
                *if(action=="tasks")arrayOf("PT08") else arrayOf("PT05","PT09"),
                before=before,after=f.snapshot(),failure=failure)
            assertNotNull(failure)
            if(action=="tasks")assertEquals(0,f.mutations) else assertEquals(1,f.mutations)
        }
    }
    @Test fun questionScopeMappingAndHostAnswerValidationStillRunThroughTheirOriginalPaths() = Fixture(temporary.newFolder()).use { f ->
        val scope=f.direct("chief-question-scope",JSONObject().put("project","lab")).getString("value")
        val question=JSONObject().put("project","lab").put("scope",f.binding).put("turn","turn").put("question","A real host question")
        assertTrue(f.direct("register-question",question).has("error"));assertNull(f.personal.transaction {meta("registered")})
        assertFalse(f.direct("register-question",question.put("scope",scope)).has("error"))
        assertEquals(f.binding,JSONObject(f.personal.transaction {requireNotNull(meta("registered"))}).getString("scope"))
        val answer=JSONObject().put("project","lab").put("version","question-version").put("note","invalid")
        assertNotNull(runCatching {f.control.readTasks("answer",answer)}.exceptionOrNull());assertNull(f.personal.transaction {meta("answer")})
        answer.put("note","host-validated")
        assertTrue((f.control.readTasks("answer",answer) as JSONObject).getBoolean("ok"))
        assertTrue(answer.similar(JSONObject(f.personal.transaction {requireNotNull(meta("answer"))})))
        f.endpoint.revoke();f.endpoint.grant(f.peer)
        assertTrue(f.direct("register-question",question).has("error"))
    }

    private class Core(root:File,val label:String):AutoCloseable {
        private val file=File(root,"$label.sqlite")
        val store=Store(JdbcSqliteDatabase(file))
        val engine=Engine(EngineOptions(store,policy={object:Policy {
            override val version="fixture";override val paused=false;override val evalTimeoutMs=60000L
            override fun gate(trigger:Trigger,thread:AgentThread,tickets:List<Ticket>)=GateResult(true,"explicit",mapOf("source" to "assistant"))
            override fun revalidate(mandate:Mandate)=true
            override fun admitsInferred(rules:List<String>)=false
        }},scope=SourceScope{_,_->ScopeResult(true)},assessor=object:Assessor{override fun request(candidate:Candidate){}},
            executor=object:Executor{override fun start(ticket:Ticket,assignment:Assignment){};override fun deliver(ticket:Ticket,assignment:Assignment){};override fun stop(ticket:Ticket,assignment:Assignment,reason:String){}},
            outbox=object:Outbox{override fun send(message:OutboundMessage)=error("No outbound");override fun status(id:String):String?=null;override fun withdraw(id:String)=error("No outbound")}))
        val id:String
        init {
            engine.receive(Trigger("original","assistant",listOf(ThreadRef("assistant","conversation")),ActorRef("assistant","owner"),true,"2026-12-01T00:00:00.000Z","Original request",emptyMap()))
            engine.evaluateDue()
            id=requireNotNull(engine.decide("original",Outcome.Accept("PRIVATE-$label","Original request",AssessmentReason.Words("Explicit request"))).ticketId)
            engine.assignmentStarted(id,store.tickets.get(id)!!.assignments.last().id)
            engine.deliveryFailed(id,store.tickets.get(id)!!.assignments.last().id,"Real delivery failure fixture")
        }
        fun read()=Store(JdbcSqliteDatabase(file)).use {requireNotNull(it.tickets.get(id)).toJson()}
        override fun close()=store.close()
    }
    private class Fixture(root:File,hasControl:Boolean=true):PcGateway,AutoCloseable {
        val profile=PcProfile("task-authority.fixture",22,"reduction-sync")
        val personal=PersonalStore(JdbcLedger(File(root,"desktop.sqlite")))
        private val replacementLibrary=PersonalStore(JdbcLedger(File(root,"replacement-personal.sqlite")))
        private val phoneStore=PersonalStore(JdbcLedger(File(root,"phone.sqlite")))
        private val client=SealedPersonalExchange(phoneStore);private val server=SealedPersonalExchange(personal)
        private val phoneId=BlobHash.of(publicKey().toByteArray()).value
        private val pair=client.saveDirectPairing(server.pairDirect(JSONObject().put("phone",phoneId).put("library",personal.libraryId.value)),personal.libraryId,phoneId){true}
        val peer get()=pair.identity
        val selected=Core(root,"selected");private val replacement=Core(root,"replacement")
        @Volatile var binding="mount-one"
        @Volatile var activeLibrary=personal
        @Volatile var generation=1L
        @Volatile var config=AppSettings(agentDirectories=listOf(AgentDirectory(File(root,"workspace").apply{mkdirs()}.path,true,projectId="lab")))
        private val queue=Executors.newSingleThreadExecutor()
        var beforeWork:()->Unit={};var afterWork:()->Unit={};var afterReply:()->Unit={}
        var mutations=0;var views=0;var reads=0;var peerUnlocked=false
        var lastReply=JSONObject();val packets=mutableListOf<JSONObject>()
        val endpoint=PhoneTaskControlDesktop(File(root,"endpoint").apply{mkdirs()},{config},{if(it=="lab")binding else ""},{server.desktopControlIdentity()},{activeLibrary.libraryId.value},
            {action,args->
                views++
                when(action) {
                    "chief-question-scope" -> binding
                    "register-question" -> personal.transaction {setMeta("registered",args.toString());JSONObject().put("ok",true)}
                    "answer" -> personal.transaction {require(args.getString("version")=="question-version"&&args.getString("note")=="host-validated");setMeta("answer",args.toString());JSONObject().put("ok",true)}
                    "tasks" -> {
                        val core=if(binding=="mount-one")selected else replacement
                        CompletableFuture.supplyAsync({beforeWork();reads++;JSONObject().put("ticket",core.read()).also{afterWork()}},queue).get(5,TimeUnit.SECONDS)
                    }
                    else -> error("Unexpected legacy task: $action")
                }
            },if(!hasControl)null else PhoneTaskControlDesktop.Control {action,args,authority->
                // As on the desktop, an answer keeps its own validation and runs under the current authorization.
                if(action=="answer") return@Control authority.withCurrent {
                    views++
                    personal.transaction {require(args.getString("version")=="question-version"&&args.getString("note")=="host-validated");setMeta("answer",args.toString());JSONObject().put("ok",true)}
                }
                require(args.getString("project")=="lab"&&args.getString("scope")==binding)
                val core=if(binding=="mount-one")selected else replacement
                CompletableFuture.supplyAsync({
                    beforeWork()
                    val result=authority.withCurrent {
                        when(action) {"cancel"->core.engine.stopTicket(args.getString("id"));"retry","resume"->core.engine.retryTicket(args.getString("id"));else->error("Unexpected control")}
                        mutations++;JSONObject().put("ok",true).put("ticket",core.id)
                    }
                    afterWork();result
                },queue).get(5,TimeUnit.SECONDS)
            })
        val control=PhoneWorkspaceControl(client,this,{profile},File(root,"questions"),{true},{},connectionGeneration={generation})
        init {endpoint.grant(peer)}
        fun args()=JSONObject().put("project","lab").put("id",selected.id).put("scope",binding)
        fun snapshot()=JSONObject().put("selected",selected.read()).put("replacement",replacement.read())
        fun change(kind:String) {when(kind) {
            "revoke"->endpoint.revoke()
            "regrant"->{endpoint.revoke();endpoint.grant(peer)}
            "library"->activeLibrary=replacementLibrary
            "scope"->binding="mount-two"
            "access"->config=config.copy(agentDirectories=emptyList())
            else->error(kind)
        }}
        fun held(action:String,after:Boolean,change:()->Unit):Throwable? {
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val barrier={entered.countDown();check(release.await(4,TimeUnit.SECONDS))}
            if(after)afterWork=barrier else beforeWork=barrier
            val pending=CompletableFuture.supplyAsync {runCatching {control.readTasks(action,args())}.exceptionOrNull()}
            try {
                assertTrue("Host did not enter the controlled queue",entered.await(3,TimeUnit.SECONDS))
                CompletableFuture.runAsync {endpoint.grant(peer);change()}.get(1,TimeUnit.SECONDS)
                peerUnlocked=true
            }finally{release.countDown()}
            return pending.get(4,TimeUnit.SECONDS)
        }
        fun trace(name:String,vararg events:String,before:JSONObject,after:JSONObject,value:JSONObject?=null,failure:Throwable?=null) {
            val dir=System.getProperty("reduction.phoneTaskEvidence")
                ?:System.getProperty("reduction.phoneWorkspaceEvidence")?.let {File(it,"task-control").path}?:return
            File(dir,"$name.json").apply {parentFile!!.mkdirs();writeText(JSONObject().put("scenario",name).put("events",JSONArray(events.toList()))
                .put("before",before).put("after",after).put("mutations",mutations).put("reads",reads).put("views",views).put("peerUnlocked",peerUnlocked)
                .put("reply",lastReply).put("packets",JSONArray(packets)).put("value",value?:JSONObject.NULL).put("failure",failure?.toString()?:JSONObject.NULL).toString(2))}
        }
        fun direct(action:String,args:JSONObject):JSONObject {
            val request=client.controlRequest(pair,JSONObject().put("protocol","workspace-control-v1").put("operation","task").put("credential",peer).put("action",action).put("args",args))
            return client.controlReply(request,server.acceptControl(request.packet) {identity,payload->endpoint.exchange(identity,payload)})
        }
        override fun sendToPinnedHost(profile:PcProfile,hostKey:String,command:String,input:ByteArray,cancellation:CancelSignal?):String {
            assertEquals(this.profile,profile);assertEquals("task-pin",hostKey);assertEquals(PhoneWorkspaceControl.COMMAND,command)
            val reply=server.acceptControl(JSONObject(input.toString(Charsets.UTF_8))) {identity,payload->
                packets+=JSONObject(payload.toString());endpoint.exchange(identity,payload).also {lastReply=JSONObject(it.toString())}
            }.toString()
            afterReply();return reply
        }
        override fun publicKey()="task-authority-phone"
        override fun pairedHostKey(profile:PcProfile)="task-pin"
        override fun isConnected()=true
        override fun connect(profile:PcProfile)=error("Unexpected connect")
        override fun info(profile:PcProfile):PcInfo=error("Unexpected info")
        override fun exec(profile:PcProfile,command:String)=error("Unpinned exec")
        override fun send(profile:PcProfile,command:String,input:ByteArray)=error("Unpinned send")
        override fun watchUpdates(profile:PcProfile,manifestUrl:String,onLine:(String)->Unit):AutoCloseable=error("Unexpected watch")
        override fun close(){queue.shutdownNow();check(queue.awaitTermination(5,TimeUnit.SECONDS));selected.close();replacement.close()}
    }
}
