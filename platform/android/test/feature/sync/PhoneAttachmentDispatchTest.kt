package com.mindtravel.reduction.feature.sync

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.settings.SettingsGateway
import com.mindtravel.reduction.core.workflow.ChiefAttachment
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.feature.chat.model.tools.DelegateTaskTool
import com.mindtravel.reduction.hardware.pc.*
import com.mindtravel.reduction.model.chat.ToolParam
import com.mindtravel.reduction.model.chat.ToolSpec
import com.mindtravel.reduction.personal.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/** AF04/AF05: real encrypted chunk transfer precedes the manifest-only delegation. */
class PhoneAttachmentDispatchTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Fixture(folder: File) : PcGateway {
        val profile = PcProfile("attachment.fixture", 22, "reduction-sync")
        val phoneStore = PersonalStore(JdbcLedger(File(folder, "phone.sqlite3")))
        val desktopStore = PersonalStore(JdbcLedger(File(folder, "desktop.sqlite3")))
        val client = SealedPersonalExchange(phoneStore)
        val server = SealedPersonalExchange(desktopStore)
        val phoneId = BlobHash.of(publicKey().toByteArray()).value
        val peer get() = requireNotNull(client.controlPairing(phoneId)).identity
        val routes = mutableListOf<String>()
        val calls = mutableListOf<JSONObject>()
        var scope = "attachments-scope"
        var failParts = false
        var cancelParts = false
        var afterSync: () -> Unit = {}
        var syncCount = 0
        val sync = PhoneSync(client, this, object : SettingsGateway {
            override fun load() = AppSettings(pcHost=profile.host, pcUser=profile.user, pcPort=profile.port)
        }, CoroutineScope(Dispatchers.Unconfined))
        val control = PhoneWorkspaceControl(client, this, { profile }, File(folder, "questions"), { true }, {},
            synchronizeAttachments = { target, hostKey, identity, _, signal ->
                syncCount++
                sync.synchronizeAttachments(target, hostKey, identity, signal)
                afterSync()
            })
        val declaration = ToolSpec(DelegateTaskTool.NAME, "Read the supplied originals", listOf(
            ToolParam("project", "Workspace", choices=listOf("fixture")), ToolParam("goal", "Goal")
        )).toJson().getJSONObject("function")

        init {
            val reply = server.pairDirect(JSONObject().put("phone",phoneId).put("library",desktopStore.libraryId.value))
            client.saveDirectPairing(reply,desktopStore.libraryId,phoneId) { true }
        }

        fun save(bytes: ByteArray): ChiefDispatchOrigin {
            val ref = phoneStore.transaction {
                val attachment = AttachmentRef(AttachmentId.new(), "原始报告.pdf", "application/pdf", putBlob(bytes.inputStream()))
                put(PersonalMessage(MessageId("attachment-message"), "user", "Read the original", 123, listOf(attachment)))
                attachment
            }
            return ChiefDispatchOrigin("attachment-message",123,
                listOf(ChiefAttachment(ref.id.value,ref.filename,ref.mediaType,ref.content.value)))
        }

        fun delegate(origin: ChiefDispatchOrigin?, signal: CancelSignal = CancelSignal()) =
            requireNotNull(control.assistantCapabilities(profile, "attachment-turn", "Read the original", origin, signal) { emptyList() }.delegation)

        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                      cancellation: CancelSignal?): String {
            assertEquals(this.profile,profile); assertEquals("attachment-pin",hostKey)
            cancellation?.ensureActive()
            if (command.contains("/control/exchange")) {
                return server.acceptControl(JSONObject(input.toString(Charsets.UTF_8))) { identity, packet ->
                    assertEquals(peer,identity)
                    val operation = packet.getString("operation")
                    routes += "control:$operation"
                    val response = JSONObject().put("protocol","workspace-control-v1")
                    when(operation) {
                        "catalog" -> response.put("value",JSONObject().put("scope",scope).put("tool",declaration)
                            .put("notifications",false).put("extensionScope",scope).put("extensions",JSONArray())
                            .put("assistantQuestionScope","questions"))
                        "call" -> {
                            calls += JSONObject(packet.toString())
                            response.put("value",JSONObject().put("project","fixture").put("status","accepted").toString())
                        }
                        else -> error("Unexpected operation $operation")
                    }
                }.toString()
            }
            val route = command.substringAfterLast('/')
            routes += "sync:$route"
            if (route == "health") return server.health().toString()
            if (route == "parts") {
                if (failParts) throw IOException("fixture interrupted original transfer")
                if (cancelParts) { requireNotNull(cancellation).cancel(); cancellation.ensureActive() }
            }
            return server.acceptTransfer(JSONObject(input.toString(Charsets.UTF_8)),route=="parts").payload.toString()
        }
        override fun publicKey() = "attachment-phone-key"
        override fun pairedHostKey(profile: PcProfile) = "attachment-pin"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = error("Unexpected connection")
        override fun close() = Unit
        override fun info(profile: PcProfile): PcInfo = error("Unexpected info")
        override fun exec(profile: PcProfile, command: String): String = error("Unpinned execution")
        override fun send(profile: PcProfile, command: String, input: ByteArray): String = error("Unpinned send")
        override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit): AutoCloseable = error("Unexpected update")
    }

    private val arguments get() = JSONObject().put("project","fixture").put("goal","Read the supplied file").toString()

    @Test fun largeOriginalIsCommittedBeforeCallAndControlCarriesOnlyManifestWithoutNotify() {
        val f = Fixture(temporary.newFolder())
        val bytes = ByteArray(2*1024*1024+17) { (it % 251).toByte() }
        val origin = f.save(bytes)
        val tool = f.delegate(origin)
        var callsBeforeTransfer = 0
        f.afterSync = {
            val message = requireNotNull(f.desktopStore.transaction { message(MessageId(origin.messageId)) })
            assertEquals(origin.attachments.single().id,message.attachments.single().id.value)
            assertArrayEquals(bytes,f.desktopStore.openOriginal(message.attachments.single().id).use { it.readBytes() })
            assertEquals("This delegation must not be sent before its originals commit", callsBeforeTransfer, f.calls.size)
        }
        tool.executeWithOutcome(arguments)
        assertEquals(1,f.syncCount)
        assertTrue(f.routes.contains("sync:parts"))
        assertTrue(f.routes.lastIndexOf("sync:exchange") < f.routes.indexOf("control:call"))
        assertEquals("control:catalog",f.routes[f.routes.indexOf("control:call")-1])
        val packet = f.calls.single()
        assertEquals(origin.messageId,packet.getString("originMessageId"))
        assertTrue(origin.attachmentsJson().similar(packet.getJSONArray("attachments")))
        assertFalse(packet.has("notify"))
        assertFalse(packet.toString().contains("base64"))
        assertTrue(packet.toString().toByteArray().size < 4096)
        // A no-more-work result is still a successful synchronization barrier.
        callsBeforeTransfer = f.calls.size
        tool.executeWithOutcome(arguments)
        assertEquals(2,f.syncCount)
        assertEquals(2,f.calls.size)
        assertTrue(f.calls[0].getJSONArray("attachments").similar(f.calls[1].getJSONArray("attachments")))
    }

    @Test fun interruptedOrCancelledTransferDoesNotDelegateAndKeepsPhoneOriginal() {
        for (cancel in listOf(false,true)) {
            val f = Fixture(temporary.newFolder())
            val bytes = ByteArray(300*1024) { 91 }
            val origin = f.save(bytes)
            val tool = f.delegate(origin)
            f.failParts = !cancel; f.cancelParts = cancel
            val failure = runCatching { tool.executeWithOutcome(arguments) }.exceptionOrNull()
            assertNotNull(failure)
            if (cancel) assertTrue(failure is CancellationException)
            assertTrue(f.calls.isEmpty())
            assertArrayEquals(bytes,f.phoneStore.openOriginal(AttachmentId(origin.attachments.single().id)).use { it.readBytes() })
        }
    }

    @Test fun authorizationChangedDuringTransferRejectsTheOldDelegation() {
        val f = Fixture(temporary.newFolder())
        val tool = f.delegate(f.save("original".toByteArray()))
        f.afterSync = { f.scope = "new-scope" }
        val failure = runCatching { tool.executeWithOutcome(arguments) }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("工作区绑定或委派权限已变化"))
        assertTrue(f.calls.isEmpty())
    }

    @Test fun legacyTextDelegationDoesNotRequireAnAttachmentTransfer() {
        val f = Fixture(temporary.newFolder())
        f.delegate(ChiefDispatchOrigin("text-only",123)).executeWithOutcome(arguments)
        assertEquals(0,f.syncCount)
        assertFalse(f.calls.single().has("attachments"))
        assertEquals("text-only",f.calls.single().getString("originMessageId"))
    }
}
