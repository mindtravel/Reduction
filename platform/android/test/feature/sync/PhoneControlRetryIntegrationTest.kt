package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.checks.phonecontrol.PhoneControlRetryDesktop
import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.plugin.model.adapters.chat.DiagnosticModelData
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.PairedApiModel
import com.mindtravel.reduction.runtime.chat.model.PairedModelRole

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.PcTransportPhase
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PhoneControlRetryIntegrationTest {
    @Test fun aLostStartAcknowledgementRetriesOneDurableEffect() = verify("lost-ack")

    @Test fun completedExecutionIsNotRepeatedAfterDesktopProcessRestart() = verify("restart-completed")

    @Test fun unknownExecutionIsNotRepeatedAfterDesktopProcessRestart() = verify("restart-unknown")

    @Test fun outerChatRetryCannotCreateAnotherExecutionForUnknownCompletion() = verify("exhaust-start", outer = true)

    private fun verify(mode: String, outer: Boolean = false) {
        val folder = Files.createTempDirectory(requireNotNull(evidence.parentFile).toPath(), "$mode-").toFile()
        Fixture(folder, mode).use { fixture ->
            var failure: Throwable? = null
            var completed = ""
            var retries = 0
            try {
                val gateway = requireNotNull(fixture.control.apiGateway(fixture.profile, fixture.model))
                if (outer) {
                    ChatSession(gateway, networkAttempts = 2, pause = {}).run(fixture.request, ToolRegistry(emptyList()),
                        object : ChatCallbacks {
                            override fun onToken(text: String) = Unit
                            override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) = Unit
                            override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) = Unit
                            override fun onRetrying(attempt: Int, attempts: Int) { retries++ }
                            override fun onCompleted(text: String) { completed = text }
                            override fun onFailed(message: String) { error(message) }
                        })
                } else {
                    gateway.stream(fixture.request) {
                        if (it is ChatStreamEvent.Content) completed += it.text
                    }
                }
            } catch (error: Throwable) {
                failure = error
            }
            val observed = fixture.observe(mode).put("completed", completed).put("outerRetries", retries)
                .put("failureType", failure?.javaClass?.name ?: JSONObject.NULL)
                .put("failureCauseType", failure?.cause?.javaClass?.name ?: JSONObject.NULL)
                .put("failureMessage", failure?.message ?: JSONObject.NULL)
                .put("unknownRequestId", failure?.let { error ->
                    runCatching { error.javaClass.getMethod("getTransportRequestId").invoke(error) as? String }.getOrNull()
                } ?: JSONObject.NULL)
            observations += observed
            File(folder, "observed.json").writeText(observed.toString(2))

            assertEquals("The operation must commit exactly one durable row", 1, observed.getInt("effects"))
            val starts = observed.getJSONArray("starts").objects()
            assertTrue("The phone must actually retry its start", starts.size >= 2)
            assertEquals("A retry must keep its business identity", 1, starts.map { it.getString("id") }.distinct().size)
            assertEquals("Every transmission must use a fresh sealed envelope", starts.size,
                starts.map { it.getString("nonce") }.distinct().size)
            assertEquals(1, starts.map { it.getString("digest") }.distinct().size)
            assertEquals(1, observed.getInt("claims"))
            if (mode.startsWith("restart-")) {
                assertEquals(2, starts.map { it.getLong("pid") }.distinct().size)
                assertTrue("The restarted endpoint must explicitly refuse replay", failure is ApiException)
                assertEquals("", completed)
                assertEquals(if (mode == "restart-unknown") 0 else 1, observed.getInt("receipts"))
            } else if (mode == "lost-ack") {
                assertNull(failure)
                assertEquals("fixture-result", completed)
            } else {
                assertTrue("Exhausted unknown completion must remain a failure", failure is ApiException)
                assertFalse("Unknown completion must not authorize another model execution",
                    failure is com.mindtravel.reduction.runtime.api.NetworkException)
                assertEquals("The outer model loop must not retry unknown completion", 0, retries)
                assertEquals("PhoneModelExecutionUncertain", failure?.javaClass?.simpleName)
                assertTrue(failure?.cause is com.mindtravel.reduction.runtime.api.NetworkException)
                assertEquals(starts.first().getString("id"), observed.getString("unknownRequestId"))
                assertEquals("", completed)
            }
        }
    }

    private class Fixture(val folder: File, mode: String) : PcGateway, AutoCloseable {
        val profile = PcProfile("fixture.invalid", 22, "reduction-sync")
        val model = PairedApiModel(PairedModelRole.ASSISTANT, "dsh", "fixture")
        val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "fixture")), emptyList(), modelPlugin = "dsh")
        private val client = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "phone.sqlite3"))))
        private val readerExecutor = Executors.newSingleThreadExecutor()
        private val terminations = mutableListOf<JSONObject>()
        private var process = start(mode)
        private var input = process.outputStream.bufferedWriter()
        private var output = process.inputStream.bufferedReader()
        val control: PhoneWorkspaceControl

        init {
            try {
                val phone = BlobHash.of(publicKey().toByteArray()).value
                val health = rpc(JSONObject().put("action", "health")).getJSONObject("value")
                val paired = rpc(JSONObject().put("action", "pair").put("phone", phone)).getJSONObject("value")
                client.saveDirectPairing(paired, LibraryId(health.getString("library")), phone) { true }
                control = PhoneWorkspaceControl(client, this, { profile }, File(folder, "questions"), { true }, {})
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }

        private fun start(behavior: String): Process {
            val java = File(System.getProperty("java.home"), "bin/java").absolutePath
            val classpath = requireNotNull(System.getProperty("reduction.phoneControlRetryClasspath"))
            val temporary = File(folder, "tmp").apply { mkdirs() }
            return ProcessBuilder(java, "-Xmx256m", "-Djava.io.tmpdir=" + temporary.absolutePath,
                "-cp", classpath, PhoneControlRetryDesktopMain::class.java.name,
                folder.absolutePath, behavior, System.getProperty("reduction.phoneControlRetryDoubleEffect", "false"))
                .redirectError(ProcessBuilder.Redirect.appendTo(File(folder, "desktop.stderr.log"))).start()
        }

        private fun rpc(query: JSONObject): JSONObject {
            input.write(query.toString())
            input.newLine()
            input.flush()
            val line = readerExecutor.submit<String?> { output.readLine() }.get(15, TimeUnit.SECONDS)
            if (line == null) {
                check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() in setOf(73, 74)) {
                    "Unexpected desktop exit: " + File(folder, "desktop.stderr.log").readText()
                }
                terminations += JSONObject().put("pid", PhoneControlRetryDesktop.pid(process)).put("exitCode", process.exitValue())
                process = start("normal")
                input = process.outputStream.bufferedWriter()
                output = process.inputStream.bufferedReader()
                throw PcTransportException(PcTransportPhase.EXIT_STATUS, true, "Desktop stopped before acknowledgement")
            }
            return JSONObject(line).also { check(!it.has("fixtureError")) { it.toString() } }
        }

        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                      cancellation: CancelSignal?): String {
            assertEquals(this.profile, profile)
            assertEquals("fixture-pinned", hostKey)
            assertEquals(PhoneWorkspaceControl.COMMAND, command)
            cancellation?.ensureActive()
            val reply = rpc(JSONObject().put("action", "exchange").put("packet", JSONObject(String(input, Charsets.UTF_8))))
            return if (reply.optBoolean("lost")) "" else reply.getJSONObject("value").toString()
        }

        fun observe(mode: String): JSONObject {
            val entries = File(folder, "desktop-observations.jsonl").readLines().map(::JSONObject)
            val starts = entries.filter { it.optString("event") == "request" && it.optString("operation") == "api-start" }
            val claims = File(folder, "config/phone-model-requests").walkTopDown().filter { it.name.endsWith(".claim.json") }.toList()
            val receipts = File(folder, "config/phone-model-requests").walkTopDown().filter { it.name.endsWith(".receipt.json") }.toList()
            val effects = DriverManager.getConnection("jdbc:sqlite:" + File(folder, "effects.sqlite3").absolutePath).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM effects").use { result -> result.next(); result.getInt(1) }
                }
            }
            return JSONObject().put("mode", mode).put("folder", folder.absolutePath)
                .put("events", JSONArray(entries)).put("starts", JSONArray(starts)).put("effects", effects)
                .put("terminations", JSONArray(terminations))
                .put("claims", claims.size).put("receipts", receipts.size)
                .put("claimIds", JSONArray(claims.map { JSONObject(it.readText()).getString("transportRequestId") }))
        }

        override fun publicKey() = "fixture-phone-public-key"
        override fun pairedHostKey(profile: PcProfile) = "fixture-pinned"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = Unit
        override fun info(profile: PcProfile): PcInfo = error("Unexpected info")
        override fun exec(profile: PcProfile, command: String): String = error("Unpinned command")
        override fun send(profile: PcProfile, command: String, input: ByteArray): String = error("Unpinned command")
        override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit): AutoCloseable = error("Unexpected watch")
        override fun close() {
            try {
                if (process.isAlive) runCatching { rpc(JSONObject().put("action", "stop")) }
            } finally {
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
                readerExecutor.shutdownNow()
                check(readerExecutor.awaitTermination(3, TimeUnit.SECONDS))
            }
        }
    }

    companion object {
        private val observations = CopyOnWriteArrayList<JSONObject>()
        private val evidence = File(requireNotNull(System.getProperty("reduction.phoneControlRetryEvidence",
            File(requireNotNull(System.getProperty("java.io.tmpdir")), "phone-control-retry/observed.json").absolutePath)))
            .also { requireNotNull(it.parentFile).mkdirs() }

        @JvmStatic @AfterClass fun saveObservations() {
            evidence.writeText(JSONObject().put("schema", 1).put("producer", "PhoneControlRetryIntegrationTest")
                .put("scenarios", JSONArray(observations)).toString(2))
        }
    }
}

/** A real independent desktop JVM, with an upstream operation that never deduplicates writes. */
object PhoneControlRetryDesktopMain {
    @JvmStatic fun main(args: Array<String>) {
        val folder = File(args[0])
        val behavior = args[1]
        val doubleEffect = args[2].toBoolean()
        val exchange = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "desktop.sqlite3"))))
        val committed = CountDownLatch(1)
        val effects = File(folder, "effects.sqlite3")
        DriverManager.getConnection("jdbc:sqlite:" + effects.absolutePath).use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS effects(id INTEGER PRIMARY KEY AUTOINCREMENT, marker TEXT NOT NULL)") }
        }
        fun observe(value: JSONObject) {
            synchronized(committed) {
                value.put("pid", PhoneControlRetryDesktop.currentPid())
                FileChannel.open(File(folder, "desktop-observations.jsonl").toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { channel ->
                    val bytes = ByteBuffer.wrap((value.toString() + "\n").toByteArray(Charsets.UTF_8))
                    while (bytes.hasRemaining()) channel.write(bytes)
                    channel.force(true)
                }
            }
        }
        val upstream = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                repeat(if (doubleEffect) 2 else 1) {
                    DriverManager.getConnection("jdbc:sqlite:" + effects.absolutePath).use { connection ->
                        connection.prepareStatement("INSERT INTO effects(marker) VALUES(?)").use { statement ->
                            statement.setString(1, "fixture-effect")
                            statement.executeUpdate()
                        }
                    }
                }
                observe(JSONObject().put("event", "effect-committed"))
                committed.countDown()
                if (behavior == "restart-unknown") CountDownLatch(1).await()
                onEvent(ChatStreamEvent.Content("fixture-result"))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        val role = RoleModelProfile("dsh", mapOf("dsh" to ModelApi("https://unused.invalid/v1", "fixture", "fixture-key")))
        val endpoint = PhoneControlRetryDesktop(File(folder, "config").apply { mkdirs() },
            AppSettings(roleModels = RoleModels(role, role, role)), { exchange.desktopControlIdentity() }, upstream)
        var firstId: String? = null
        var lost = false
        val reader = PhoneControlRetryDesktop.input()
        while (true) {
            val line = reader.readLine() ?: break
            val command = JSONObject(line)
            if (command.getString("action") == "stop") { println(JSONObject().put("stopped", true)); break }
            val response = try {
                when (command.getString("action")) {
                    "health" -> JSONObject().put("value", exchange.health())
                    "pair" -> {
                        val value = exchange.pairDirect(JSONObject().put("phone", command.getString("phone"))
                            .put("library", exchange.health().getString("library")))
                        endpoint.grant(requireNotNull(exchange.desktopControlIdentity()))
                        JSONObject().put("value", value)
                    }
                    "exchange" -> {
                        val packet = command.getJSONObject("packet")
                        var startId: String? = null
                        var accepted = false
                        val reply = exchange.acceptControl(packet) { identity, payload ->
                            observe(JSONObject().put("event", "request").put("operation", payload.getString("operation"))
                                .put("id", payload.optString("id")).put("nonce", packet.getString("nonce"))
                                .put("digest", payload.optJSONObject("request")?.let(DiagnosticModelData::requestDigest) ?: ""))
                            endpoint.exchange(identity, payload).also { result ->
                                if (payload.getString("operation") == "api-start") {
                                    startId = payload.getString("id")
                                    accepted = !result.has("error")
                                    observe(JSONObject().put("event", "start-response").put("id", startId)
                                        .put("accepted", accepted).put("error", result.optString("error")))
                                }
                            }
                        }
                        if (accepted && startId != null && firstId == null) firstId = startId
                        val drop = accepted && startId == firstId &&
                            ((behavior == "lost-ack" && !lost) || behavior == "exhaust-start" || behavior.startsWith("restart-"))
                        if (drop) {
                            check(committed.await(5, TimeUnit.SECONDS)) { "Upstream effect was not committed" }
                            if (behavior == "restart-completed") {
                                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                                while (File(folder, "config/phone-model-requests").walkTopDown().none { it.name.endsWith(".receipt.json") }) {
                                    check(System.nanoTime() < deadline) { "Execution receipt was not saved" }
                                    Thread.sleep(5)
                                }
                            }
                            observe(JSONObject().put("event", "reply-lost").put("id", startId).put("behavior", behavior))
                            if (behavior.startsWith("restart-")) Runtime.getRuntime().halt(if (behavior == "restart-unknown") 73 else 74)
                            lost = true
                            JSONObject().put("lost", true)
                        } else JSONObject().put("value", reply)
                    }
                    else -> error("Unknown fixture command")
                }
            } catch (failure: Throwable) {
                JSONObject().put("fixtureError", failure.javaClass.name + ": " + failure.message)
            }
            println(response.toString())
        }
    }
}

private fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)
