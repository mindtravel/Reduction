package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.card.openPersonalLibrary
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.AgentDirectory
import com.mindtravel.reduction.core.settings.LibrarySettings
import com.mindtravel.reduction.core.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.personal.MessageId
import com.mindtravel.reduction.personal.PersonalMessage
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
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

            val proof = JSONObject()
            val initialChoice = checkResponse(select("superagent"))
            assertEquals("superagent", initialChoice.getString("active"))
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
                native.answer(JSONObject(question.toString()).put("decision", "archive"), "")
            }
            proof.put("oldAnswerRejected", oldAnswer.javaClass.simpleName)
            assertEquals("legacy", checkResponse(select("legacy")).getString("active"))
            assertEquals(original.content, desktop.workspaces.read("demo", "ticket/" + task).getString("goal"))
            val reopened = desktop.workspaces.questions().getJSONObject(0)
            assertEquals(question.getString("version"), reopened.getString("version"))
            proof.put("legacyOriginalQuestion", question.getString("version"))
                .put("legacyReopenedQuestion", reopened.getString("version"))
            assertEquals(TaskHarnessKind.LEGACY, TaskHarnessSettings(config).load())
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
