package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Exercise the Android catalog/parser/executor and real sealed transport, not a copied read tool. */
class PhoneWorkspaceReadToolTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun desktopTaskModelsStayBoundToTheCurrentAuthorizedConnection() {
        val f = Fixture(temporary.newFolder())
        val trace = JSONArray()
        fun observe(event: String, expected: String?) {
            val calls=f.operations()
            val facts=f.control.modelAvailability()
            val role=facts?.optJSONObject("taskRoles")?.optJSONObject("assistant")
            assertEquals(event,expected,role?.getString("model"))
            assertFalse(facts?.optJSONObject("roles")?.has("assistant")==true)
            assertEquals(event,calls,f.operations())
            trace.put(JSONObject().put("event",event).put("role",role?:JSONObject.NULL).put("requests",calls.size))
        }
        fun authorize() {
            f.authorized=true
            f.model="test-a"
            f.control.verifyConnection(f.profile,CancelSignal())
            observe("PM01",f.model)
        }
        authorize()
        assertEquals(1,f.changes)
        f.control.drain(f.profile)
        assertEquals("No duplicate event for identical roles",1,f.changes)
        f.model="test-b"
        f.control.drain(f.profile)
        observe("PM02",f.model)
        assertEquals(2,f.changes)
        f.generation++
        observe("PM03",null)
        authorize()
        f.authorized=false
        f.control.verifyConnection(f.profile,CancelSignal())
        observe("PM04",null)
        assertEquals(4,f.changes)
        authorize()
        f.replacePeer()
        observe("PM05",null)
        System.getProperty("reduction.phoneWorkspaceEvidence")?.let {
            File(it,"paired-models.json").apply { parentFile.mkdirs();writeText(trace.toString()) }
        }
    }

    @Test fun declaredReadToolForwardsCurrentScopeArgumentsAndStructuredPages() {
        val fixture = Fixture(temporary.newFolder())
        val registry = fixture.registry()
        val declaration = registry.specs().single().toResponsesJson()
        assertTrue(fixture.declaration.similar(declaration))
        val schema = declaration.getJSONObject("parameters")
        assertEquals(listOf("summary"), schema.getJSONArray("required").strings())
        assertEquals("integer", schema.getJSONObject("properties").getJSONObject("offset").getString("type"))

        val pages = listOf(
            arguments("directory", 0) to JSONObject().put("view", "directory").put("total", 1).put("offset", 0)
                .put("items", JSONArray().put(JSONObject().put("project", "课题甲").put("pendingTasks", 61).put("pendingQuestions", 31))),
            arguments("tasks", 30) to JSONObject().put("view", "tasks").put("project", "课题甲")
                .put("total", 61).put("offset", 30).put("nextOffset", 60)
                .put("items", JSONArray().put(JSONObject().put("target", "order/31").put("title", "核对样本").put("status", "待验收"))),
            arguments("questions", 30) to JSONObject().put("view", "questions").put("project", "课题甲")
                .put("total", 31).put("offset", 30)
                .put("items", JSONArray().put(JSONObject().put("order", "31").put("kind", "input")
                    .put("text", "采用哪份样本？").put("choices", JSONArray(listOf("甲", "乙")))))
        )
        for ((args, expected) in pages) {
            fixture.result = ToolExecution(expected.toString())
            val actual = registry.executeWithOutcome("read_workspace", args.toString())
            assertEquals(ToolExecution.Status.SUCCEEDED, actual.status)
            assertNull(actual.errorCode)
            assertTrue(expected.similar(JSONObject(actual.text)))
            val packet = fixture.packets.last()
            assertEquals(setOf("protocol", "operation", "credential", "turn", "scope", "tool", "arguments"), packet.keySet())
            assertEquals("extension-call", packet.getString("operation"))
            assertEquals(fixture.peer, packet.getString("credential"))
            assertEquals(Fixture.TURN, packet.getString("turn"))
            assertEquals(fixture.scope, packet.getString("scope"))
            assertEquals("read_workspace", packet.getString("tool"))
            assertTrue(args.similar(packet.getJSONObject("arguments")))
        }
        assertEquals(listOf("catalog", "extension-call", "extension-call", "extension-call"), fixture.operations())
        assertEquals(0, fixture.localFallbacks)
    }

    @Test fun remoteToolFailureKeepsItsFailureStatusAndErrorCode() {
        val fixture = Fixture(temporary.newFolder())
        val registry = fixture.registry()
        fixture.result = ToolExecution("工作区授权已变化", status = ToolExecution.Status.FAILED, errorCode = "permission")
        val actual = registry.executeWithOutcome("read_workspace", arguments("questions").toString())
        assertEquals(ToolExecution.Status.FAILED, actual.status)
        assertEquals("permission", actual.errorCode)
        assertEquals("工作区授权已变化", actual.text)
        assertEquals(listOf("catalog", "extension-call"), fixture.operations())
    }

    @Test fun staleScopeIsRejectedAndOnlyAFreshCatalogSuppliesTheNewScope() {
        val fixture = Fixture(temporary.newFolder())
        val stale = fixture.registry()
        val oldScope = fixture.scope
        fixture.scope = "new-workspace-scope"
        val rejected = stale.executeWithOutcome("read_workspace", arguments("tasks").toString())
        assertEquals(ToolExecution.Status.FAILED, rejected.status)
        assertTrue(rejected.text.contains("桌面工具授权已变化"))
        assertFalse(rejected.text.contains(PRIVATE_RESULT))
        assertEquals(oldScope, fixture.packets.last().getString("scope"))

        val fresh = fixture.registry().executeWithOutcome("read_workspace", arguments("tasks").toString())
        assertEquals(ToolExecution.Status.SUCCEEDED, fresh.status)
        assertEquals(fixture.scope, fixture.packets.last().getString("scope"))
        assertEquals(listOf("catalog", "extension-call", "catalog", "extension-call"), fixture.operations())
    }

    @Test fun replacingThePairedLibraryCannotSendCachedToolArgumentsToTheNewPeer() {
        val fixture = Fixture(temporary.newFolder())
        val registry = fixture.registry()
        val originalPeer = fixture.peer
        fixture.replacePeer()
        assertNotEquals(originalPeer, fixture.peer)
        val sent = fixture.packets.size
        val rejected = registry.executeWithOutcome("read_workspace", arguments("questions").toString())
        assertEquals(ToolExecution.Status.FAILED, rejected.status)
        assertFalse(rejected.text.contains(PRIVATE_RESULT))
        assertEquals("Cached arguments must be rejected before a request is sealed for a different library", sent, fixture.packets.size)
        assertEquals(listOf(originalPeer), fixture.packetPeers)

        val fresh = fixture.registry().executeWithOutcome("read_workspace", arguments("questions").toString())
        assertEquals(ToolExecution.Status.SUCCEEDED, fresh.status)
        assertEquals(fixture.peer, fixture.packetPeers.last())
    }

    @Test fun replacingThePairedLibraryWhileReadingDiscardsTheOldSuccessfulReply() {
        val fixture = Fixture(temporary.newFolder())
        val registry = fixture.registry()
        val originalPeer = fixture.peer
        fixture.afterExtensionReply = fixture::replacePeer
        val rejected = registry.executeWithOutcome("read_workspace", arguments("questions").toString())
        assertNotEquals(originalPeer, fixture.peer)
        assertEquals(ToolExecution.Status.FAILED, rejected.status)
        assertTrue(rejected.text.contains("控制回执的个人库配对已变化"))
        assertFalse(rejected.text.contains(PRIVATE_RESULT))
        assertEquals(listOf("catalog", "extension-call"), fixture.operations())
        assertEquals(listOf(originalPeer, originalPeer), fixture.packetPeers)
    }

    @Test fun unpairedPhoneDoesNotAcquireADesktopReadTool() {
        val fixture = Fixture(temporary.newFolder(), paired = false)
        assertTrue(fixture.registry().specs().isEmpty())
        assertEquals(1, fixture.localFallbacks)
        assertTrue(fixture.packets.isEmpty())
    }

    @Test fun pwp02PhoneOlderThanDesktopIsToldToUpdate() {
        val fixture = Fixture(temporary.newFolder())
        fixture.workspaceProtocol = WorkspaceAssistantProtocol.PROTOCOL + "-next"
        val error = runCatching { fixture.registry() }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("电脑返回了旧版工作区目录，请更新配对两端", error?.message)
    }

    @Test fun pwp03PhoneNewerThanDesktopIsToldToUpdate() {
        val fixture = Fixture(temporary.newFolder())
        fixture.workspaceProtocol = WorkspaceAssistantProtocol.PROTOCOL + "-previous"
        val error = runCatching { fixture.registry() }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("电脑返回了旧版工作区目录，请更新配对两端", error?.message)
    }

    private class Fixture(private val folder: File, paired: Boolean = true) : TestPcGateway() {
        val profile = PcProfile("workspace-read.fixture", 22, "reduction-sync")
        private val phoneStore = PersonalStore(JdbcLedger(File(folder, "phone.sqlite3")))
        private val client = SealedPersonalExchange(phoneStore)
        private val phone = BlobHash.of(publicKey().toByteArray(Charsets.UTF_8)).value
        private var desktopNumber = 0
        private var desktop = newDesktop()
        val peer get() = requireNotNull(client.controlPairing(phone)).identity
        var scope = "workspace-read-scope"
        var workspaceProtocol = WorkspaceAssistantProtocol.PROTOCOL
        var result = ToolExecution(JSONObject().put("items", JSONArray(listOf(PRIVATE_RESULT))).toString())
        var afterExtensionReply: (() -> Unit)? = null
        val packets = mutableListOf<JSONObject>()
        val packetPeers = mutableListOf<String>()
        var localFallbacks = 0
        val declaration = ToolSpec("read_workspace", "读取已授权工作区待办", listOf(
            ToolParam("summary", "向用户说明本次读取"),
            ToolParam("view", "directory、tasks 或 questions", required = false, choices = listOf("directory", "tasks", "questions")),
            ToolParam("project", "已授权工作区", required = false),
            ToolParam("offset", "分页偏移", required = false, jsonType = JsonType.Integer)
        )).toResponsesJson()
        var generation=1L
        var changes=0
        var model="test-a"
        var authorized=true
        val control = PhoneWorkspaceControl(client, this, { profile }, File(folder, "questions"), { true }, {},
            connectionGeneration={generation},taskModelsChanged={changes++})

        init { if (paired) pairCurrentDesktop() }

        private fun newDesktop() = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "desktop-" + desktopNumber++ + ".sqlite3"))))

        private fun pairCurrentDesktop() {
            val library = LibraryId(desktop.health().getString("library"))
            val reply = desktop.pairDirect(JSONObject().put("phone", phone).put("library", library.value))
            client.saveDirectPairing(reply, library, phone) { true }
        }

        fun replacePeer() {
            // Only isolated fixture metadata is reset; both pairings use the production handshake.
            phoneStore.transaction {
                setMeta("seal.desktopLibrary", null)
                setMeta("seal.ownPhone", null)
                setMeta("seal.desktopKey", null)
            }
            desktop = newDesktop()
            pairCurrentDesktop()
            scope = "workspace-read-scope-" + desktopNumber
        }

        fun registry(): ToolRegistry {
            val capabilities = control.assistantCapabilities(profile, TURN, "盘点当前工作区", null, CancelSignal()) {
                localFallbacks++
                emptyList()
            }
            return ToolRegistry(capabilities.extensions)
        }

        fun operations() = packets.map { it.getString("operation") }

        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                      cancellation: CancelSignal?): String {
            assertEquals(this.profile, profile)
            assertEquals("workspace-read-pin", hostKey)
            assertEquals(PhoneWorkspaceControl.COMMAND, command)
            cancellation?.ensureActive()
            var extension = false
            val reply = desktop.acceptControl(JSONObject(String(input, Charsets.UTF_8))) { identity, packet ->
                packets += JSONObject(packet.toString())
                packetPeers += identity
                extension = packet.getString("operation") == "extension-call"
                val response = JSONObject().put("protocol", "workspace-control-v1")
                val taskRoles=JSONObject().put("assistant",JSONObject().put("provider","fixture")
                    .put("model",model).put("configured",true))
                when {
                    packet.getString("credential") != identity -> response.put("error", "手机授权已撤销")
                    !authorized -> response.put("value",JSONObject())
                    packet.getString("operation")=="notifications" -> response.put("taskRoles",taskRoles).put("value",JSONArray())
                    packet.getString("operation") == "catalog" -> response.put("value", JSONObject()
                        .put("workspaceProtocol",workspaceProtocol).put("workspaceTools",JSONArray()).put("authorizationScope","read-auth-generation")
                        .put("extensionScope", scope).put("extensions", JSONArray().put(declaration))
                        .put("assistantQuestionScope", "questions-scope").put("apiModels", JSONObject()).put("taskRoles",taskRoles))
                    extension && packet.getString("scope") != scope -> response.put("error", "桌面工具授权已变化")
                    extension -> {
                        assertEquals("read_workspace", packet.getString("tool"))
                        response.put("value", JSONObject().put("text", result.text).put("status", result.status.name)
                            .put("errorCode", result.errorCode))
                    }
                    else -> error("Unexpected control operation: " + packet.getString("operation"))
                }
            }
            if (extension) afterExtensionReply?.let { hook -> afterExtensionReply = null; hook() }
            return reply.toString()
        }

        override fun publicKey() = "workspace-read-phone-key"
        override fun pairedHostKey(profile: PcProfile) = "workspace-read-pin"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = error("Unexpected connection")
        override fun info(profile: PcProfile): PcInfo = error("Unexpected info")
        override fun exec(profile: PcProfile, command: String): String = error("Unpinned execution")
        override fun send(profile: PcProfile, command: String, input: ByteArray): String = error("Unpinned send")

        companion object { const val TURN = "workspace-read-turn" }
    }

    private fun arguments(view: String, offset: Int = 0) = JSONObject()
        .put("summary", "查看工作区待办").put("view", view).put("offset", offset).apply {
            if (view != "directory") put("project", "课题甲")
        }

    private fun JSONArray.strings() = (0 until length()).map(::getString)

    companion object { private const val PRIVATE_RESULT = "PRIVATE_WORKSPACE_RESULT_MUST_NOT_LEAK" }
}
