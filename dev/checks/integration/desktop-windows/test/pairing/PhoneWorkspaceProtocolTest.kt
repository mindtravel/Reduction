package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantSubmission
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantToolsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceChoice
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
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
import java.util.concurrent.*

/** Actual sealed endpoint, registered AssistantTools, persisted originals and core receipts. */
class PhoneWorkspaceProtocolTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun catalogBindsOriginalAndExposesOnlyTheNewRegisteredToolGroup() = fixture().use { h ->
        val catalog=h.catalog()
        assertEquals(AssistantTools.PROTOCOL,catalog.getString("workspaceProtocol")); assertFalse(catalog.has("tool"))
        val tools=catalog.getJSONArray("workspaceTools")
        // The binding also carries the desktop assistant's card reading; the phone catalog must not offer it.
        assertEquals(listOf("send_request","read_result","ask_workspace"),(0 until tools.length()).map { tools.getJSONObject(it).getString("name") })
        assertEquals(setOf("project", "brief", "attachments"),tools.getJSONObject(0).getJSONObject("parameters").getJSONObject("properties").keySet())
        assertTrue(catalog.getString("scope").isNotBlank()); assertTrue(catalog.getString("authorizationScope").isNotBlank())
        val noOrigin=h.send(h.packet("catalog")).getJSONObject("value")
        assertEquals(0,noOrigin.getJSONArray("workspaceTools").length()); assertFalse(noOrigin.has("scope"))
        assertTrue(h.store.read.recentTriggers().isEmpty())
    }
    @Test fun pwp01SameProtocolOnBothSidesServesToolsAndRunsThem() = fixture().use { h ->
        val catalog = h.catalog()
        assertEquals(AssistantTools.PROTOCOL, catalog.getString("workspaceProtocol"))
        val tools = catalog.getJSONArray("workspaceTools")
        assertEquals(listOf("send_request", "read_result", "ask_workspace"),
            (0 until tools.length()).map { tools.getJSONObject(it).getString("name") })
        val result = h.send(h.call(catalog.getString("scope"))).getJSONObject("value")
        assertEquals(ToolExecution.Status.SUCCEEDED.name, result.getString("status"))
        assertEquals(1, h.store.read.recentTriggers().size)
    }
    @Test fun pwp02OlderPhoneThanDesktopIsToldToUpdate() = fixture().use { h ->
        val reply = h.send(h.packet("catalog").put("workspaceProtocol", "superagent-assistant-v1"))
        assertEquals("工作区协议不兼容，请更新配对两端", reply.getString("error"))
        assertTrue(h.store.read.recentTriggers().isEmpty())
    }
    @Test fun pwp03NewerPhoneThanDesktopIsToldToUpdate() = fixture().use { h ->
        val reply = h.send(h.packet("catalog").put("workspaceProtocol", WorkspaceAssistantProtocol.PROTOCOL + "-next"))
        assertEquals("工作区协议不兼容，请更新配对两端", reply.getString("error"))
        assertTrue(h.store.read.recentTriggers().isEmpty())
    }
    @Test fun actualSubmissionUsesStoredTextAndStableMessageIdentity() = fixture().use { h ->
        val lease=h.catalog().getString("scope")
        val first=h.send(h.call(lease)).getJSONObject("value")
        assertEquals(ToolExecution.Status.SUCCEEDED.name,first.getString("status"))
        val receipt=JSONObject(first.getString("text")); assertEquals("stored",receipt.getString("received"))
        assertEquals(Fixture.BRIEF,h.store.read.recentTriggers().single().text)
        assertFalse("the user's saved words are not handed to the workspace",h.store.read.recentTriggers().single().text.contains(Fixture.ORIGINAL))
        h.engine.evaluateDue(); h.engine.decide(receipt.getString("triggerId"),Outcome.Accept("One task",Fixture.ORIGINAL,AssessmentReason.Words("Explicit request")))
        val retry=h.send(h.call(lease)).getJSONObject("value")
        assertEquals("duplicate",JSONObject(retry.getString("text")).getString("received"))
        assertEquals(1,h.store.read.recentTriggers().size); assertEquals(1,h.store.tickets.list().size)
        assertEquals(2,h.originalChecks)
    }
    @Test fun legacyProtocolDescriptorAndInjectedMetadataAreRejected() = fixture().use { h ->
        val old=h.packet("catalog").apply { remove("workspaceProtocol") }
        assertTrue(h.send(old).has("error"))
        val lease=h.catalog().getString("scope")
        for (field in listOf("goal","messageId","actor","human","text")) {
            val result=h.send(h.call(lease).put("arguments",JSONObject().put("project","lab").put(field,"forged")))
            assertEquals(ToolExecution.Status.FAILED.name,result.getJSONObject("value").getString("status"))
        }
        assertTrue(h.send(h.call(lease).put("text","forged original")).has("error"))
        val altered=h.call(lease).apply { getJSONObject("origin").put("at",124) }
        assertTrue(h.send(altered).has("error"))
        assertTrue(h.store.read.recentTriggers().isEmpty()); assertEquals(0,h.originalChecks)
    }
    @Test fun wrongLibraryConversationAndNonUserOriginalNeverEnterTheCore() = fixture().use { h ->
        assertTrue(h.send(h.packet("catalog").put("origin",h.origin().put("libraryId","foreign"))).has("error"))
        assertTrue(h.send(h.packet("catalog").put("origin",h.origin().put("conversationId","diagnostic-turn"))).has("error"))
        val lease=h.catalog().getString("scope")
        h.personal.transaction { put(requireNotNull(message(MessageId(h.messageId))).copy(role="assistant")) }
        val result=h.send(h.call(lease)).getJSONObject("value")
        assertEquals(ToolExecution.Status.FAILED.name,result.getString("status"))
        assertTrue(h.store.read.recentTriggers().isEmpty())
    }
    @Test fun workspaceChangesInvalidateBothCatalogScopeAndAdoptionAuthorization() = fixture().use { h ->
        val first=h.catalog(); val baseline=h.send(h.packet("catalog")).getJSONObject("value")
        h.binding="replacement-mount"
        val next=h.catalog()
        assertNotEquals(first.getString("scope"),next.getString("scope"))
        assertNotEquals(baseline.getString("authorizationScope"),next.getString("authorizationScope"))
        assertTrue(h.send(h.call(first.getString("scope"))).has("error")); assertTrue(h.store.read.recentTriggers().isEmpty())
        val before=next.getString("authorizationScope")
        h.config=h.config.copy(agentDirectories=emptyList())
        assertNotEquals(before,h.send(h.packet("catalog")).getJSONObject("value").getString("authorizationScope"))
    }
    @Test fun revocationDoesNotDeadlockAQueuedRuntimeOperation() = fixture().use { h ->
        val lease=h.catalog().getString("scope"); val entered=CountDownLatch(1); val release=CountDownLatch(1)
        h.beforeAuthorized={ entered.countDown(); check(release.await(5,TimeUnit.SECONDS)) }
        val pending=CompletableFuture.supplyAsync { h.send(h.call(lease)) }
        try {
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            CompletableFuture.runAsync { h.endpoint.manage("revoke") }.get(2,TimeUnit.SECONDS)
        } finally { release.countDown() }
        assertTrue(pending.get(3,TimeUnit.SECONDS).has("error")); assertTrue(h.store.read.recentTriggers().isEmpty())
    }
    @Test fun readDoesNotCreateAnOriginalAndDropsItsReplyAfterRevocation() = fixture().use { h ->
        val origin=h.origin().put("messageId","not-synchronized")
        val catalog=h.send(h.packet("catalog").put("origin",origin)).getJSONObject("value")
        val response=h.send(h.call(catalog.getString("scope"),"read_result",origin)).getJSONObject("value")
        assertEquals(ToolExecution.Status.SUCCEEDED.name,response.getString("status"))
        assertNull(h.personal.transaction { message(MessageId("not-synchronized")) }); assertTrue(h.store.read.recentTriggers().isEmpty())
        h.afterRead={ h.endpoint.manage("revoke") }
        val refused=h.send(h.call(catalog.getString("scope"),"read_result",origin))
        assertTrue(refused.has("error")); assertFalse(refused.toString().contains("PRIVATE_READ_RESULT"))
    }
    @Test fun resultReferencePassesThroughTheSealedToolCall() = fixture().use { h ->
        val lease = h.catalog().getString("scope")
        val submitted = JSONObject(h.send(h.call(lease)).getJSONObject("value").getString("text"))
        val reference = submitted.getJSONObject("requestReference")
        fun read(ref: JSONObject) = h.send(h.call(lease, "read_result").put("arguments",
            JSONObject().put("project", "lab").put("reference", ref))).getJSONObject("value")
        val received = read(reference)
        assertEquals(ToolExecution.Status.SUCCEEDED.name, received.getString("status"))
        val result = JSONObject(received.getString("text")).getJSONObject("result")
        assertTrue(reference.similar(result.getJSONObject("reference")))
        val forged = read(JSONObject(reference.toString()).put("workspaceIdentity", "different-machine"))
        assertEquals(ToolExecution.Status.FAILED.name, forged.getString("status"))
        assertFalse(forged.toString().contains("PRIVATE_READ_RESULT"))
    }
    @Test fun typedAcksAreValidatedAndPassedToTheAuthenticatedReceiptStore() = fixture().use { h ->
        val id="a".repeat(64)
        fun ack(receipt:JSONObject?)=h.packet("ack-notification").apply { remove("turn"); remove("workspaceProtocol") }.put("id",id).apply { if(receipt!=null)put("receipt",receipt) }
        val saved=JSONObject().put("outcome","saved").put("displayed","Actual saved text")
        assertTrue(h.send(ack(saved)).getBoolean("value"))
        assertTrue(saved.similar(h.personal.transaction { JSONObject(requireNotNull(meta("receipt:"+id))) }))
        val calls=h.receiptCalls
        assertTrue(h.send(ack(saved.put("task","fake"))).has("error")); assertEquals(calls,h.receiptCalls)
        assertTrue(h.send(ack(JSONObject().put("outcome","cleared").put("clearedAt",0))).has("error"))
        val cleared=JSONObject().put("outcome","cleared").put("clearedAt",300L)
        assertTrue(h.send(ack(cleared)).getBoolean("value"))
        h.send(ack(null)); assertEquals("remote_accepted",h.personal.transaction { meta("legacy:"+id) })
        assertTrue(cleared.similar(h.personal.transaction { JSONObject(requireNotNull(meta("receipt:"+id))) }))
    }
    @Test fun messageIdentityMayUseTheFullPersonalIdRangeWithoutUuidParsing() = fixture("message-"+"x".repeat(192)).use { h ->
        val result=h.send(h.call(h.catalog().getString("scope")).put("notify",true)).getJSONObject("value")
        assertEquals(ToolExecution.Status.SUCCEEDED.name,result.getString("status"))
        assertEquals(h.messageId,h.store.read.recentTriggers().single().meta["originMessageId"])
        assertFalse(result.getBoolean("awaitingNotification")) // This fixture has not registered a Source delivery route.
    }

    @Test fun attachmentsTravelWithTheRequestAndMalformedOnesAreRefused() = fixture().use { h ->
        val lease=h.catalog().getString("scope")
        val text="交接验收 正文"
        val sent=h.send(h.call(lease).put("arguments",JSONObject().put("project","lab").put("brief",Fixture.BRIEF)
            .put("attachments",JSONArray().put(JSONObject().put("name","交接验收.txt").put("text",text))))).getJSONObject("value")
        assertEquals(ToolExecution.Status.SUCCEEDED.name,sent.getString("status"))
        val receipt=JSONObject(sent.getString("text"))
        assertEquals("stored",receipt.getString("received"))
        val attachment=receipt.getJSONArray("attachments").getJSONObject(0)
        assertEquals("交接验收.txt",attachment.getString("name"))
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) },attachment.getString("sha256"))

        val refused=h.send(h.call(lease).put("arguments",JSONObject().put("project","lab").put("brief",Fixture.BRIEF)
            .put("attachments",JSONArray().put(JSONObject().put("name","a/b.txt").put("text",text))))).getJSONObject("value")
        assertEquals(ToolExecution.Status.FAILED.name,refused.getString("status"))
        assertEquals("invalid_arguments",refused.getString("errorCode"))
        assertEquals(1,h.store.read.recentTriggers().size)
    }

    private fun fixture(id:String="message-original")=Fixture(folder.newFolder(),id)
    private class Fixture(root:File,val messageId:String):AutoCloseable {
        val personal=PersonalStore(JdbcLedger(File(root,"personal.sqlite")))
        private val phone=SealedPersonalExchange(PersonalStore(JdbcLedger(File(root,"phone.sqlite"))))
        private val desktop=SealedPersonalExchange(personal)
        private val phoneId=BlobHash.of("phone-protocol-fixture".toByteArray()).value
        private val pair=phone.saveDirectPairing(desktop.pairDirect(JSONObject().put("phone",phoneId).put("library",personal.libraryId.value)),personal.libraryId,phoneId) { true }
        val store=Store(JdbcSqliteDatabase(File(root,"core.sqlite")))
        private val control=Executors.newSingleThreadExecutor()
        var config=AppSettings(agentDirectories=listOf(AgentDirectory(File(root,"work").apply { mkdirs() }.path,true,projectId="lab")))
        var binding="mount-one"
        var originalChecks=0
        var receiptCalls=0
        var beforeAuthorized:()->Unit={}
        var afterRead:()->Unit={}
        val engine=Engine(EngineOptions(store,policy={object:Policy {
            override val version="test"; override val paused=false; override val evalTimeoutMs=60000L
            override fun gate(trigger:Trigger,thread:AgentThread,tickets:List<Ticket>)=GateResult(true,"explicit",mapOf("source" to "assistant"))
            override fun revalidate(mandate:Mandate)=true
            override fun admitsInferred(rules:List<String>)=false
        }},scope=SourceScope{_,_->ScopeResult(true)},assessor=object:Assessor{override fun request(candidate:Candidate){}},
            executor=object:Executor{override fun start(ticket:Ticket,assignment:Assignment){};override fun deliver(ticket:Ticket,assignment:Assignment){};override fun stop(ticket:Ticket,assignment:Assignment,reason:String){}},
            outbox=object:Outbox{override fun send(message:OutboundMessage)=error("No delivery registered");override fun status(id:String):String?=null;override fun withdraw(id:String)=error("No delivery registered")}))
        val endpoint=PhoneAssistantEndpoint(File(root,"endpoint").apply{mkdirs()},{config},{binding},{desktop.desktopControlIdentity()},{personal.libraryId.value},
            acknowledgeNotification={source,id,receipt->
                receiptCalls++
                personal.transaction {
                    require(source.startsWith("phone/"))
                    if(receipt==null)setMeta("legacy:"+id,"remote_accepted") else setMeta("receipt:"+id,receipt.toString())
                    if(receipt==null)meta("legacy:"+id)=="remote_accepted" else meta("receipt:"+id)==receipt.toString()
                }
            },assistantTools={AssistantToolBinding(emptyList(),emptyList())},taskView={_,_->error("No legacy task action")}) { _,access,turn ->
            val workspace=AssistantWorkspaceRef("lab",access.bindings.single().second)
            val reference=AssistantMessageRef(turn.origin.libraryId!!,turn.origin.conversationId!!,turn.origin.messageId)
            val ingress=AssistantIngress(workspace,object:AssistantIngressHost {
                override fun <T> withAuthorizedMessage(selected:AssistantWorkspaceRef,ref:AssistantMessageRef,accept:(PersistedAssistantMessage)->T):T = personal.transaction {
                    require(selected==workspace&&ref==reference&&libraryId.value==ref.libraryId)
                    val message=requireNotNull(message(MessageId(ref.messageId)))
                    val attachments=message.attachments.map { OriginAttachment(it.id.value,it.filename,it.mediaType,it.content.value) }
                    require(message.role=="user"&&message.at==turn.origin.at&&attachments==turn.origin.attachments) { "Original identity changed" }
                    originalChecks++
                    accept(PersistedAssistantMessage(ref,AssistantMessageRole.USER,"library-owner",message.at,message.content,
                        attachments.map{AssistantOriginal(it.id,it.name,it.mediaType,it.sha256)}))
                }
            },engine)
            AssistantTools(reference,listOf(AssistantWorkspaceChoice("lab",workspace)),object:AssistantToolsHost {
                override fun submit(selected:AssistantWorkspaceRef,ref:AssistantMessageRef,brief:String,
                                    attachments: List<com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment>):AssistantSubmission = CompletableFuture.supplyAsync({
                    beforeAuthorized(); turn.authorization.withCurrent { require(selected==workspace); AssistantSubmission(ingress.submit(ref,brief),false) }
                },control).get(5,TimeUnit.SECONDS)
                override fun read(selected:AssistantWorkspaceRef,query:String?,reference:WorkspaceResultRef?):JSONObject = CompletableFuture.supplyAsync({
                    val result=turn.authorization.withCurrent {
                        require(selected==workspace)
                        JSONObject().put("result","PRIVATE_READ_RESULT").put("count",store.read.recentTriggers().size)
                            .putOpt("reference", reference?.toJson())
                    }
                    afterRead();result
                },control).get(5,TimeUnit.SECONDS)
            }, cardTools = CardReadTools({ CardRepository(personal, File(root,"cards-render")) }).tools()).binding
        }
        init { personal.transaction { put(PersonalMessage(MessageId(messageId),"user",ORIGINAL,123)) }; endpoint.authorizeLibraryPeer(pair.identity) }
        fun origin()=JSONObject().put("libraryId",personal.libraryId.value).put("conversationId",ASSISTANT_MAIN_CONVERSATION)
            .put("messageId",messageId).put("at",123).put("attachments",JSONArray())
        fun packet(operation:String)=JSONObject().put("protocol",PhoneAssistantEndpoint.PROTOCOL).put("workspaceProtocol",PhoneAssistantEndpoint.WORKSPACE_PROTOCOL)
            .put("operation",operation).put("credential",pair.identity).put("turn","stable-turn")
        fun catalog()=send(packet("catalog").put("origin",origin())).getJSONObject("value")
        fun call(scope:String,tool:String="send_request",original:JSONObject=origin())=packet("call").put("scope",scope).put("tool",tool).put("origin",original)
            .put("arguments",if(tool==WorkspaceAssistantProtocol.SEND_REQUEST)JSONObject().put("project","lab").put("brief",BRIEF) else JSONObject().put("project","lab"))
        fun send(payload:JSONObject):JSONObject {
            val request=phone.controlRequest(pair,payload)
            val reply=desktop.acceptControl(request.packet) {identity,value->endpoint.handle(identity,value,value.toString().toByteArray().size)}
            return phone.controlReply(request,reply)
        }
        override fun close() { control.shutdownNow(); check(control.awaitTermination(5,TimeUnit.SECONDS)); store.close() }
        companion object {
            const val ORIGINAL="Exactly the saved original 🔬"
            const val BRIEF="请把这次要核对的内容整理成清楚的结论，列出发现和需要我确认的地方。"
        }
    }
}
