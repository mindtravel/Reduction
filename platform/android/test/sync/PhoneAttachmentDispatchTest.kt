package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.platform.android.sync.PhoneSync
import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.standard.chat.history.synchronizeWorkspaceOriginal
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantSubmission
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantToolsBinding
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
import com.mindtravel.reduction.plugin.harness.superagent.core.Executor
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
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/** Real sealed full-message/original sync, production tools and Engine/SQLite receipts. */
class PhoneAttachmentDispatchTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Fixture(folder: File, adopt: Boolean = true) : PcGateway, AutoCloseable {
        val profile = PcProfile("attachment.fixture", 22, "reduction-sync")
        val phoneStore = PersonalStore(JdbcLedger(File(folder, "phone.sqlite3")))
        val desktopStore = PersonalStore(JdbcLedger(File(folder, "desktop.sqlite3")))
        val client = SealedPersonalExchange(phoneStore)
        val server = SealedPersonalExchange(desktopStore)
        val phoneId = BlobHash.of(publicKey().toByteArray()).value
        val peer get() = requireNotNull(client.controlPairing(phoneId)).identity
        val records = Store(JdbcSqliteDatabase(File(folder, "core.sqlite3")))
        val workspace = AssistantWorkspaceRef("fixture", "binding")
        val routes = mutableListOf<String>()
        val calls = mutableListOf<JSONObject>()
        val originalReads = mutableListOf<String>()
        val acceptedOrigins = mutableListOf<DispatchOrigin>()
        val catalogs = mutableListOf<JSONObject>()
        var synchronizedMessage: JSONObject? = null
        var scope = "attachments-scope"
        var authorizationScope = "grant-one"
        var failParts = false
        var cancelParts = false
        var oldProtocol = false
        var afterSync: () -> Unit = {}
        var syncCount = 0
        var readCount = 0
        val coroutineScope = CoroutineScope(Dispatchers.Unconfined)
        val sync = PhoneSync(client, this, object : SettingsGateway {
            override fun load() = AppSettings(pcHost=profile.host, pcUser=profile.user, pcPort=profile.port)
        }, coroutineScope)
        val control = PhoneWorkspaceControl(client, this, { profile }, File(folder, "questions"), { true }, {},
            synchronizeOriginal = { target, hostKey, identity, origin, signal ->
                syncCount++
                synchronizeWorkspaceOriginal(phoneStore, origin, signal) {
                    sync.synchronizeAttachments(target, hostKey, identity, signal)
                    synchronizedMessage = desktopStore.transaction {
                        message(MessageId(origin.messageId))?.let { saved ->
                            JSONObject().put("messageId", saved.id.value).put("role", saved.role).put("text", saved.content)
                                .put("at", saved.at).put("libraryId", libraryId.value).put("attachments", saved.attachments.size)
                        }
                    }
                    afterSync()
                }.also {
                    acceptedOrigins.add(it)
                }
            })
        val engine = Engine(EngineOptions(records, policy = { object : Policy {
            override val version = "fixture"
            override val paused = false
            override val evalTimeoutMs = 60000L
            override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>) = GateResult(true, "explicit", mapOf("source" to "assistant"))
            override fun revalidate(mandate: Mandate) = true
            override fun admitsInferred(rules: List<String>) = false
        } }, scope = SourceScope { _, _ -> ScopeResult(true) },
            assessor = object : Assessor { override fun request(candidate: Candidate) {} },
            executor = object : Executor {
                override fun start(ticket: Ticket, assignment: Assignment) {}
                override fun deliver(ticket: Ticket, assignment: Assignment) {}
                override fun stop(ticket: Ticket, assignment: Assignment, reason: String) {}
            }, outbox = object : Outbox {
                override fun send(message: OutboundMessage) = error("No source reply in this fixture")
                override fun status(id: String): String? = null
                override fun withdraw(id: String) = error("No source reply in this fixture")
            }))
        init {
            val reply = server.pairDirect(JSONObject().put("phone",phoneId).put("library",desktopStore.libraryId.value))
            client.saveDirectPairing(reply,desktopStore.libraryId,phoneId) { true }
            if (adopt) sync.synchronizeAttachments(profile, "attachment-pin", peer, CancelSignal())
            routes.clear()
        }
        fun save(bytes: ByteArray? = null, role: String = "user", text: String = "Read the original"): DispatchOrigin = phoneStore.transaction {
            val attachments = if (bytes == null) emptyList() else listOf(AttachmentRef(AttachmentId.new(), "原始报告.pdf", "application/pdf", putBlob(bytes.inputStream())))
            put(PersonalMessage(MessageId("attachment-message"), role, text, 123, attachments))
            DispatchOrigin("attachment-message",123,attachments.map { OriginAttachment(it.id.value,it.filename,it.mediaType,it.content.value) },
                libraryId.value, ASSISTANT_MAIN_CONVERSATION)
        }
        fun tools(origin: DispatchOrigin?, signal: CancelSignal = CancelSignal()) =
            requireNotNull(control.assistantCapabilities(profile, "attachment-turn", "MODEL TEXT MUST NOT REPLACE THE ORIGINAL", origin, signal) { emptyList() }.workspaceTools)
        fun sendTool(origin: DispatchOrigin, signal: CancelSignal = CancelSignal()) = tools(origin, signal).single { it.spec.name == AssistantTools.SEND_REQUEST }
        private fun fromWire(value: JSONObject) = DispatchOrigin(value.getString("messageId"), value.getLong("at"),
            value.getJSONArray("attachments").let { a -> (0 until a.length()).map { OriginAttachment.fromJson(a.getJSONObject(it)) } },
            value.getString("libraryId"), value.getString("conversationId"))
        private fun binding(origin: DispatchOrigin): AssistantToolsBinding {
            require(origin.libraryId == desktopStore.libraryId.value && origin.conversationId == ASSISTANT_MAIN_CONVERSATION)
            val reference = AssistantMessageRef(origin.libraryId!!, origin.conversationId!!, origin.messageId)
            val ingress = AssistantIngress(workspace, object : AssistantIngressHost {
                override fun <T> withAuthorizedMessage(selected: AssistantWorkspaceRef, actual: AssistantMessageRef, accept: (PersistedAssistantMessage) -> T): T = desktopStore.transaction {
                    require(selected == workspace && actual == reference && libraryId.value == actual.libraryId)
                    val saved = requireNotNull(message(MessageId(actual.messageId))) { "Original missing on desktop" }
                    require(saved.role == "user" && saved.at == origin.at) { "Original is not the captured user message" }
                    val files = saved.attachments.map { OriginAttachment(it.id.value,it.filename,it.mediaType,it.content.value) }
                    require(files == origin.attachments) { "Original manifest changed" }
                    for (file in saved.attachments) require(BlobHash.of(desktopStore.openOriginal(file.id).use { it.readBytes() }) == file.content)
                    originalReads.add(saved.content)
                    accept(PersistedAssistantMessage(actual, AssistantMessageRole.USER, "library-owner", saved.at, saved.content,
                        files.map { AssistantOriginal(it.id,it.name,it.mediaType,it.sha256) }))
                }
            }, engine)
            return AssistantTools(reference, listOf(AssistantWorkspaceChoice("fixture", workspace)), object : AssistantToolsHost {
                override fun submit(selected: AssistantWorkspaceRef, actual: AssistantMessageRef, brief: String,
                                    attachments: List<com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment>): AssistantSubmission {
                    require(selected == workspace); return AssistantSubmission(ingress.submit(actual, brief), false)
                }
                override fun read(selected: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject {
                    require(selected == workspace); readCount++
                    val triggers = if (reference == null) records.read.recentTriggers()
                    else listOf(requireNotNull(records.triggers.get(reference.resource.removePrefix("trigger/"))))
                    return JSONObject().put("triggers",JSONArray(triggers.map { it.toJson() }))
                }
            }).binding
        }
        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray, cancellation: CancelSignal?): String {
            assertEquals(this.profile,profile); assertEquals("attachment-pin",hostKey); cancellation?.ensureActive()
            if (command.contains("/control/exchange")) {
                return server.acceptControl(JSONObject(input.toString(Charsets.UTF_8))) { identity, packet ->
                    assertEquals(peer,identity)
                    val operation = packet.getString("operation")
                    routes += "control:" + operation
                    val response = JSONObject().put("protocol","workspace-control-v1")
                    when(operation) {
                        "catalog" -> {
                            if (oldProtocol) response.put("value",JSONObject().put("tool",JSONObject().put("name","delegate_task"))
                                .put("extensionScope",scope).put("extensions",JSONArray()).put("assistantQuestionScope","questions"))
                            else {
                                require(packet.getString("workspaceProtocol") == AssistantTools.PROTOCOL)
                                val tools = packet.optJSONObject("origin")?.let { binding(fromWire(it)).tools }.orEmpty()
                                response.put("value",JSONObject().put("workspaceProtocol",AssistantTools.PROTOCOL).put("authorizationScope",authorizationScope)
                                    .put("scope",scope).put("workspaceTools",JSONArray(tools.map { it.spec.toResponsesJson() })).put("notifications",false)
                                    .put("extensionScope",scope).put("extensions",JSONArray()).put("assistantQuestionScope","questions"))
                            }
                        }
                        "call" -> {
                            require(packet.getString("workspaceProtocol") == AssistantTools.PROTOCOL && packet.getString("scope") == scope)
                            calls += JSONObject(packet.toString())
                            val result = ToolRegistry(binding(fromWire(packet.getJSONObject("origin"))).tools).executeWithOutcome(packet.getString("tool"),packet.getJSONObject("arguments").toString())
                            response.put("value",JSONObject().put("workspaceProtocol",AssistantTools.PROTOCOL).put("text",result.text)
                                .put("status",result.status.name).put("errorCode",result.errorCode).put("awaitingNotification",result.awaitingNotification)
                                .put("notificationProject",result.notificationProject))
                        }
                        else -> error("Unexpected operation " + operation)
                    }
                    if (operation == "catalog") catalogs += JSONObject(response.toString())
                    response
                }.toString()
            }
            val route = command.substringAfterLast('/')
            routes += "sync:" + route
            if (route == "health") return server.health().toString()
            if (route == "parts") {
                if (failParts) throw IOException("fixture interrupted original transfer")
                if (cancelParts) { requireNotNull(cancellation).cancel(); cancellation.ensureActive() }
            }
            return server.acceptTransfer(JSONObject(input.toString(Charsets.UTF_8)),route=="parts").payload.toString()
        }
        fun replacePeer() {
            desktopStore.transaction { setMeta("seal.phone",null); setMeta("seal.key",null) }
            val reply=server.pairDirect(JSONObject().put("phone",phoneId).put("library",desktopStore.libraryId.value))
            phoneStore.transaction { setMeta("seal.desktopLibrary",null); setMeta("seal.ownPhone",null); setMeta("seal.desktopKey",null) }
            client.saveDirectPairing(reply,desktopStore.libraryId,phoneId) { true }
        }
        override fun publicKey() = "attachment-phone-key"
        override fun pairedHostKey(profile: PcProfile) = "attachment-pin"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = error("Unexpected connection")
        override fun close() { coroutineScope.cancel(); records.close() }
        override fun info(profile: PcProfile): PcInfo = error("Unexpected info")
        override fun exec(profile: PcProfile, command: String): String = error("Unpinned execution")
        override fun send(profile: PcProfile, command: String, input: ByteArray): String = error("Unpinned send")
        override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit): AutoCloseable = error("Unexpected update")
    }
    private val arguments get() = JSONObject().put("project","fixture").put("brief",BRIEF).toString()
    private val readArguments get() = JSONObject().put("project","fixture").toString()
    private fun trace(name: String, vararg steps: Pair<String, JSONObject>) {
        val output = System.getProperty("reduction.phoneWorkspaceEvidence") ?: return
        File(output, "$name.json").apply { parentFile.mkdirs(); writeText(JSONObject().put("scenario", name)
            .put("steps", JSONArray(steps.map { JSONObject().put("event", it.first).put("proof", it.second) })).toString(2)) }
    }
    private fun catalog(f: Fixture) = "FP01" to f.catalogs.first { it.getJSONObject("value").getJSONArray("workspaceTools").length() > 0 }.getJSONObject("value")
    private fun sync(f: Fixture) = "FP03" to requireNotNull(f.synchronizedMessage)
    private fun dispatch(f: Fixture) = "FP05" to f.calls.last()
    private fun refusal(f: Fixture, failure: Throwable?) = JSONObject().put("error", failure?.toString())
        .put("calls", f.calls.size).put("triggers", f.records.read.recentTriggers().size)

    @Test fun largeOriginalAndUserMessageCommitBeforeRegisteredToolCall() = Fixture(temporary.newFolder()).use { f ->
        val bytes = ByteArray(2*1024*1024+17) { (it % 251).toByte() }
        val origin = f.save(bytes); val tool = f.sendTool(origin)
        f.afterSync = {
            val message = requireNotNull(f.desktopStore.transaction { message(MessageId(origin.messageId)) })
            assertEquals(origin.attachments.single().id,message.attachments.single().id.value)
            assertArrayEquals(bytes,f.desktopStore.openOriginal(message.attachments.single().id).use { it.readBytes() })
            assertTrue(f.calls.isEmpty())
        }
        val result = tool.executeWithOutcome(arguments)
        assertEquals("stored",JSONObject(result.text).getString("received"))
        assertEquals(1,f.syncCount); assertTrue(f.routes.contains("sync:parts"))
        assertTrue(f.routes.lastIndexOf("sync:exchange") < f.routes.indexOf("control:call"))
        assertEquals("control:catalog",f.routes[f.routes.indexOf("control:call")-1])
        val packet = f.calls.single(); val captured = packet.getJSONObject("origin")
        assertEquals(origin.messageId,captured.getString("messageId"))
        assertTrue(origin.attachmentsJson().similar(captured.getJSONArray("attachments")))
        assertFalse(packet.has("text")); assertFalse(packet.has("notify")); assertFalse(packet.toString().contains("base64"))
        assertEquals(listOf("Read the original"),f.originalReads)
        trace("send", catalog(f), sync(f), dispatch(f), "FP08" to JSONObject().put("status",result.status.name)
            .put("receipt",JSONObject(result.text)).put("triggers",f.records.read.recentTriggers().size))
    }
    @Test fun textOnlyMessageAlsoSynchronizesAndRetriesOneSourceIdentity() = Fixture(temporary.newFolder()).use { f ->
        val origin = f.save(text="Exact original text"); val tool=f.sendTool(origin)
        val first=JSONObject(tool.executeWithOutcome(arguments).text)
        f.engine.evaluateDue()
        val decision=f.engine.decide(first.getString("triggerId"), Outcome.Accept("One task","Exact original text",AssessmentReason.Words("Explicit request")))
        assertNotNull(decision.ticketId); assertEquals(1,f.records.tickets.list().size)
        val retry=JSONObject(tool.executeWithOutcome(arguments).text)
        assertEquals("duplicate",retry.getString("received")); assertEquals(first.getString("triggerId"),retry.getString("triggerId"))
        assertEquals(2,f.syncCount); assertEquals(1,f.records.read.recentTriggers().size); assertEquals(1,f.records.tickets.list().size)
        assertEquals(BRIEF,f.records.read.recentTriggers().single().text)
        assertFalse("the user's saved words are not handed to the workspace",f.records.read.recentTriggers().single().text.contains("Exact original text"))
    }
    @Test fun readResultDoesNotSyncOrInventAnOriginalOnTheDesktop() = Fixture(temporary.newFolder()).use { f ->
        val origin=f.save(); val read=f.tools(origin).single { it.spec.name == AssistantTools.READ_RESULT }
        val result=read.executeWithOutcome(readArguments)
        assertTrue(JSONObject(result.text).getJSONObject("result").has("triggers"))
        assertEquals(0,f.syncCount); assertEquals(1,f.readCount); assertTrue(f.records.read.recentTriggers().isEmpty())
        assertNull(f.desktopStore.transaction { message(MessageId(origin.messageId)) })
        trace("read",catalog(f),"FP06" to JSONObject().put("call",f.calls.single()).put("syncs",f.syncCount)
            .put("desktopMessagePresent",f.desktopStore.transaction { message(MessageId(origin.messageId)) }!=null),
            "FP08" to JSONObject().put("status",result.status.name).put("receipt",JSONObject(result.text)).put("triggers",0))
    }
    @Test fun phoneFollowsTheTypedReferenceReturnedByItsSubmission() = Fixture(temporary.newFolder()).use { f ->
        val origin = f.save()
        val submitted = JSONObject(f.sendTool(origin).execute(JSONObject().put("project","fixture").put("brief",BRIEF).toString()))
        val reference = submitted.getJSONObject("requestReference")
        val reader = f.tools(origin).single { it.spec.name == AssistantTools.READ_RESULT }
        val args = JSONObject().put("project", "fixture").put("reference", reference)
        val result = JSONObject(reader.execute(args.toString())).getJSONObject("result")
        assertEquals(BRIEF, result.getJSONArray("triggers").getJSONObject(0).getString("text"))
        assertTrue(reference.similar(f.calls.last().getJSONObject("arguments").getJSONObject("reference")))
        val calls = f.calls.size
        assertThrows(IllegalArgumentException::class.java) { reader.execute(args.put("query", "extra").toString()) }
        assertEquals(calls, f.calls.size)
        assertEquals(1, f.syncCount)
    }

    @Test fun initialAdoptionUsesActualLibraryAndOriginalReadback() = Fixture(temporary.newFolder(),adopt=false).use { f ->
        val origin=f.save(text="Before adopting the library")
        assertNotEquals(origin.libraryId,f.desktopStore.libraryId.value)
        val tool=f.sendTool(origin)
        assertEquals(f.desktopStore.libraryId,f.phoneStore.libraryId)
        assertEquals(f.desktopStore.libraryId.value,f.acceptedOrigins.single().libraryId)
        val result=JSONObject(tool.executeWithOutcome(arguments).text)
        assertEquals(2,f.syncCount)
        assertEquals(AssistantIngress.triggerId(AssistantMessageRef(f.desktopStore.libraryId.value,ASSISTANT_MAIN_CONVERSATION,origin.messageId)),result.getString("triggerId"))
        assertEquals(BRIEF,f.records.read.recentTriggers().single().text)
    }
    @Test fun adoptionRefusesChangedMessageOrAuthorization() {
        for (changed in listOf("body","role","grant")) Fixture(temporary.newFolder(),adopt=false).use { f ->
            val origin=f.save()
            f.afterSync = {
                when(changed) {
                    "body" -> f.phoneStore.transaction { put(requireNotNull(message(MessageId(origin.messageId))).copy(content="Changed during sync")) }
                    "role" -> f.phoneStore.transaction { put(requireNotNull(message(MessageId(origin.messageId))).copy(role="assistant")) }
                    else -> f.authorizationScope="new-grant"
                }
            }
            assertNotNull(runCatching { f.sendTool(origin) }.exceptionOrNull())
            assertTrue(f.calls.isEmpty()); assertTrue(f.records.read.recentTriggers().isEmpty())
        }
    }
    @Test fun interruptedOrCancelledTransferNeverSubmitsAndKeepsPhoneOriginal() {
        for (cancel in listOf(false,true)) Fixture(temporary.newFolder()).use { f ->
            val bytes=ByteArray(300*1024) { 91 }; val origin=f.save(bytes)
            val signal=CancelSignal(); val tool=f.sendTool(origin,signal)
            f.failParts=!cancel; f.cancelParts=cancel
            val failure=runCatching { tool.executeWithOutcome(arguments) }.exceptionOrNull()
            assertNotNull(failure); if(cancel)assertTrue(failure is CancellationException)
            assertTrue(f.calls.isEmpty()); assertTrue(f.records.read.recentTriggers().isEmpty())
            assertArrayEquals(bytes,f.phoneStore.openOriginal(AttachmentId(origin.attachments.single().id)).use { it.readBytes() })
            trace("sync-failed-$cancel",catalog(f),"FP04" to refusal(f,failure))
        }
    }
    @Test fun scopeOrPeerChangeDuringSyncRejectsTheCapturedTool() {
        for (change in listOf("scope","peer")) Fixture(temporary.newFolder()).use { f ->
            val tool=f.sendTool(f.save())
            f.afterSync={ if(change=="scope")f.scope="new-scope" else f.replacePeer() }
            val failure=runCatching { tool.executeWithOutcome(arguments) }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(f.calls.isEmpty()); assertTrue(f.records.read.recentTriggers().isEmpty())
            trace("changed-$change",catalog(f),sync(f),"FP07" to refusal(f,failure))
        }
    }
    @Test fun wrongLibraryAndLegacyDeclarationsAreRejected() = Fixture(temporary.newFolder()).use { f ->
        val origin=f.save()
        assertNotNull(runCatching { f.sendTool(origin.copy(libraryId="wrong-library")) }.exceptionOrNull())
        assertTrue(f.routes.isEmpty())
        f.oldProtocol=true
        val legacy=runCatching { f.sendTool(origin) }.exceptionOrNull()
        assertNotNull(legacy)
        assertEquals(0,f.syncCount); assertTrue(f.calls.isEmpty())
        trace("legacy","FP02" to refusal(f,legacy))
    }
    @Test fun modelArgumentsCannotReplaceTextIdentityOrLegacyTaskFields() = Fixture(temporary.newFolder()).use { f ->
        val tool=f.sendTool(f.save())
        for (field in listOf("message","text","origin","libraryId","messageId","actor","goal","orderTitle","parentTicket")) {
            assertNotNull(runCatching { tool.executeWithOutcome(JSONObject().put("project","fixture").put("brief",BRIEF).put(field,"forged").toString()) }.exceptionOrNull())
        }
        assertEquals(0,f.syncCount); assertTrue(f.calls.isEmpty())
    }
    @Test fun desktopRejectsANonUserOriginalEvenAfterAValidTransfer() = Fixture(temporary.newFolder()).use { f ->
        val origin=f.save(); val tool=f.sendTool(origin)
        f.afterSync={ f.desktopStore.transaction { put(requireNotNull(message(MessageId(origin.messageId))).copy(role="assistant")) } }
        val result=tool.executeWithOutcome(arguments)
        assertEquals(com.mindtravel.reduction.runtime.loading.tool.ToolExecution.Status.FAILED,result.status)
        assertTrue(f.records.read.recentTriggers().isEmpty())
        trace("host-refused",catalog(f),sync(f),dispatch(f),"FP09" to JSONObject().put("status",result.status.name)
            .put("text",result.text).put("triggers",f.records.read.recentTriggers().size))
    }
    private companion object {
        const val BRIEF = "请把这次交接验收的内容整理成一份完整说明，写明结论和需要我确认的地方。"
    }
}
