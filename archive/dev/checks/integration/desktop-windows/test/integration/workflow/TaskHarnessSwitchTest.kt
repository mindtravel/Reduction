package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.app.desktophost.host.Desktop
import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint
import com.mindtravel.reduction.app.desktophost.host.desktopTaskHarnessSettings
import com.mindtravel.reduction.app.desktophost.prepareDesktopSockets



import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.Duration

class TaskHarnessSwitchTest {
    @get:Rule val temporary = TemporaryFolder()

    @Before fun requireWindowsHost() {
        assumeTrue("needs a Windows host: drive-letter workspace paths", File.separatorChar == '\\')
    }

    @Test fun realDesktopSelectionIsExclusiveAndLegacyStartupErrorNeverStartsSuperAgent() {
        prepareDesktopSockets()
        val root = temporary.newFolder()
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val folder = File(root, "demo").apply { mkdirs() }
        val store = openPersonalLibrary(data) { JdbcLedger(File(data, "personal.sqlite3")) }
        val settings = DesktopSettings(config, LibrarySettings(store))
        val initial = settings.loadForEdit()
        settings.save(initial.copy(agentDirectories = listOf(AgentDirectory(folder.path, false, projectId = "demo"))), initial)
        val original = PersonalMessage(MessageId("legacy-mode-entry"), "user", "核对测试文件", System.currentTimeMillis())
        store.transaction { put(original) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val desktop = Desktop(data, config, server.address.port)
        try {
            server.createContext("/", desktop::handle)
            server.start()
            val client = HttpClient.newHttpClient()
            fun post(path: String, args: JSONObject = JSONObject()): HttpResponse<String> =
                client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:" + server.address.port + path))
                    .header("X-Reduction", "1").header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(45)).POST(HttpRequest.BodyPublishers.ofString(args.toString())).build(),
                    HttpResponse.BodyHandlers.ofString())
            fun select(kind: String) = post("/task-harness", JSONObject().put("kind", kind))
            fun checkResponse(response: HttpResponse<String>): JSONObject {
                assertEquals(response.body(), 200, response.statusCode())
                return JSONObject(response.body())
            }

            val phoneStore = com.mindtravel.reduction.data.storage.library.PersonalStore(JdbcLedger(File(root, "phone.sqlite3")))
            val phone = com.mindtravel.reduction.data.sync.SealedPersonalExchange(phoneStore)
            val invitation = checkResponse(post("/chief/phone-invitation", JSONObject().put("action", "create")))
            val join = phone.requestInvitation(invitation.getString("code"), store.libraryId, "a".repeat(64))
            val pairing = phone.finishInvitation(join, checkResponse(post("/personal/join", join.packet))) { true }
            fun pairedTask(action: String, args: JSONObject = JSONObject()): Any {
                val packet = phone.controlRequest(pairing, JSONObject()
                    .put("protocol", PhoneAssistantEndpoint.PROTOCOL).put("credential", pairing.identity)
                    .put("operation", "task").put("action", action).put("args", args))
                val reply = phone.controlReply(packet, checkResponse(post("/control/exchange", packet.packet)))
                assertFalse(reply.toString(), reply.has("error"))
                return reply.get("value")
            }
            fun verifyPairedTasks(kind: String) {
                val directory = pairedTask("workspaces") as JSONObject
                assertEquals(kind + "-workspace-v1", directory.getString("protocol"))
                val question = desktop.workspaces.ask("", "paired-" + kind, "确认这次测试？", emptyList())
                val version = question.getString("version")
                fun pending(): Boolean {
                    val questions = pairedTask("questions") as JSONArray
                    return (0 until questions.length()).any { questions.getJSONObject(it).getString("version") == version }
                }
                assertTrue(pending())
                val reply = pairedTask("answer", JSONObject().put("project", "").put("order", question.getString("order"))
                    .put("version", version).put("decision", "archive").put("note", "")) as JSONObject
                assertTrue(reply.getBoolean("ok"))
                assertFalse(pending())
            }

            val proof = JSONObject()
            val initialChoice = checkResponse(select("superagent"))
            assertEquals("superagent", initialChoice.getString("active"))
            verifyPairedTasks("superagent")
            val legacyOpenedOnNative = File(data, "harness.sqlite3").exists()
            assertFalse(legacyOpenedOnNative)
            proof.put("initial", initialChoice).put("legacyOpenedOnNative", legacyOpenedOnNative)

            val lock = File(data, "workspace-chiefs/host.lock").apply { parentFile.mkdirs() }
            FileChannel.open(lock.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use {
                    val failure = select("legacy")
                    assertEquals(400, failure.statusCode())
                    assertTrue(JSONObject(failure.body()).getString("error").isNotBlank())
                    val choice = checkResponse(post("/task-harness"))
                    assertEquals("legacy", choice.getString("kind"))
                    assertTrue(choice.isNull("active"))
                    val directoryFailure = post("/chief/directory")
                    assertEquals(400, directoryFailure.statusCode())
                    proof.put("failureStatus", failure.statusCode()).put("afterFailure", choice)
                        .put("taskStatusAfterFailure", directoryFailure.statusCode())
                }
            }
            val legacyChoice = checkResponse(select("legacy"))
            assertEquals("legacy", legacyChoice.getString("active"))
            proof.put("legacy", legacyChoice)
            verifyPairedTasks("legacy")
            val legacy = desktop.workspaces
            val legacyDirectory = JSONArray(post("/chief/directory").body())
            assertEquals("demo", legacyDirectory.getJSONObject(0).getString("id"))
            val question = legacy.ask("demo", "legacy-turn", "核对哪一版？", emptyList())
            assertEquals(1, legacy.questions().length())
            val origin = ChiefDispatchOrigin(original.id.value, original.at, emptyList(), store.libraryId.value, ASSISTANT_MAIN_CONVERSATION)
            val tools = legacy.bindAssistant(origin, "legacy-turn", AssistantWorkspaceAccess.resolve(settings.load(), legacy::scope),
                ChiefNotificationTarget.DESKTOP, notify = false).tools
            val receipt = JSONObject(tools.single { it.spec.name == "send_request" }.execute("""{"project":"demo"}"""))
            val task = receipt.getString("id")
            assertEquals(original.content, legacy.read("demo", "ticket/" + task).getString("goal"))

            assertEquals("superagent", checkResponse(select("superagent")).getString("active"))
            assertThrows(IllegalStateException::class.java) { legacy.questions() }
            FileChannel.open(lock.toPath(), StandardOpenOption.WRITE).use { channel ->
                requireNotNull(channel.tryLock()) { "TH03: legacy host lease survived switching" }.close()
            }
            proof.put("legacyLeaseReleased", true)
            val native = desktop.workspaces
            assertEquals(0, native.read("demo").getInt("tickets_total"))
            assertEquals(0, native.questions().length())
            val oldAnswer = assertThrows(IllegalStateException::class.java) {
                native.answer(JSONObject(question.toString()).put("decision", "archive").put("note", ""), "")
            }
            proof.put("oldAnswerRejected", oldAnswer.javaClass.simpleName)
            assertEquals("legacy", checkResponse(select("legacy")).getString("active"))
            assertEquals(original.content, desktop.workspaces.read("demo", "ticket/" + task).getString("goal"))
            val reopened = desktop.workspaces.questions().getJSONObject(0)
            assertEquals(question.getString("version"), reopened.getString("version"))
            proof.put("legacyOriginalQuestion", question.getString("version"))
                .put("legacyReopenedQuestion", reopened.getString("version"))
            assertEquals("legacy", desktopTaskHarnessSettings(config).load())
            System.getProperty("desktopSuperAgentEvidence")?.let { path ->
                File(path).mkdirs()
                File(path, "task-harness-switch.json").writeText(proof.toString(2))
            }
        } finally {
            server.stop(0)
            desktop.closeWorkspaces()
        }
    }
}
