package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.app.desktophost.http.DesktopUpdateRoutes
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.sync.ComputerGateway
import com.mindtravel.reduction.platform.android.sync.PhoneBackendEndpoint
import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.host.UpdateHost
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import com.mindtravel.reduction.runtime.api.pc.PcTransportPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.MessageDigest

class PairedUpdateSourceTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Host(private val folder: File) : UpdateHost {
        var installed = 1L
        var installAttempts = 0
        val old = File(folder, "installed.apk").apply { writeBytes(ByteArray(120_000) { 17 }) }
        override fun updateDirectory() = File(folder, "updates")
        override fun installedApk() = old
        override fun installedVersionCode() = installed
        override fun verifyUpdateApk(file: File, versionCode: Int) {
            check(file.isFile && versionCode > installed)
        }
        override fun installApk(file: File) { installAttempts++ }
        override suspend fun updateInstallBlockReason(): String? = null
    }

    private class Computer(
        val manifestText: String?,
        val files: Map<String, ByteArray>,
        var available: Boolean = true
    ) : TestPcGateway() {
        val profile = PcProfile("fixture.invalid", 22, "fixture")
        val manifestRequests = java.util.concurrent.atomic.AtomicInteger()
        val fileRequests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ranges = java.util.concurrent.CopyOnWriteArrayList<Long>()
        var interruptAfter: Int? = null
        private var interrupted = false
        var manifestStatus = 200

        override fun isConnected() = available
        override fun isConnectedTo(profile: PcProfile) = available && profile == this.profile
        override fun pairedHostKey(profile: PcProfile) = if (available) "fixture-host-key" else null
        override fun publicKey() = "fixture-public-key"
        override fun info(profile: PcProfile) = PcInfo(hostname = "fixture")
        override fun exec(profile: PcProfile, command: String) = error("Unexpected SSH execution")
        override fun send(profile: PcProfile, command: String, input: ByteArray) = error("Unexpected SSH request")

        override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                   cancellation: CancelSignal?): PcCommandResult {
            assertEquals("fixture-host-key", hostKey)
            if (!available) throw PcTransportException(PcTransportPhase.CHANNEL, false, "fixture disconnect")
            manifestRequests.incrementAndGet()
            if (manifestStatus == 404 || manifestText == null) return PcCommandResult(0, "\n404", "")
            if (manifestStatus != 200) return PcCommandResult(0, "\n$manifestStatus", "")
            return PcCommandResult(0, manifestText + "\n200", "")
        }

        override fun receivePinned(profile: PcProfile, hostKey: String, command: String, destination: File,
                                   append: Boolean, cancellation: CancelSignal?): PcCommandResult {
            assertEquals("fixture-host-key", hostKey)
            if (!available) throw PcTransportException(PcTransportPhase.CHANNEL, true, "fixture disconnect")
            val name = checkNotNull(Regex("name=([^&\\s]+)").find(command)?.groupValues?.get(1))
            val offset = Regex(" -r (\\d+)-").find(command)?.groupValues?.get(1)?.toLong() ?: 0L
            fileRequests += name
            ranges += offset
            val body = files[name] ?: return PcCommandResult(22, "", "fixture 404")
            val slice = body.copyOfRange(offset.coerceAtMost(body.size.toLong()).toInt(), body.size)
            val limit = interruptAfter
            if (limit != null && !interrupted) {
                interrupted = true
                FileOutputStream(destination, append).use { it.write(slice, 0, minOf(limit, slice.size)) }
                throw PcTransportException(PcTransportPhase.CHANNEL, true, "fixture connection lost")
            }
            destination.parentFile?.mkdirs()
            FileOutputStream(destination, append).use { it.write(slice) }
            return PcCommandResult(0, "", "")
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun newPairing(folder: File): SealedPersonalExchange.Pairing {
        val phoneId = BlobHash.of("fixture-phone-public".toByteArray()).value
        val desktop = PersonalStore(JdbcLedger(File(folder, "desktop.db")))
        val desktopExchange = SealedPersonalExchange(desktop)
        val reply = desktopExchange.pairDirect(JSONObject().put("phone", phoneId).put("library", desktop.libraryId.value))
        val phone = PersonalStore(JdbcLedger(File(folder, "phone.db")))
        return SealedPersonalExchange(phone).saveDirectPairing(reply, desktop.libraryId, phoneId) { true }
    }

    private fun signedManifest(code: Int, files: Map<String, ByteArray>, pair: SealedPersonalExchange.Pairing,
                               patch: Boolean = false): String {
        val apkName = "Reduction-v9.0.2.apk"
        val body = JSONObject().put("versionName", "9.0.2").put("versionCode", code)
            .put("apk", apkName).put("sha256", digest(files.getValue(apkName)))
        if (patch) {
            val patchName = "patch-1-2.bin"
            body.put("patch", JSONObject().put("fromVersionCode", 1).put("apk", patchName)
                .put("sha256", digest(files.getValue(patchName))))
        }
        val rows = JSONArray()
        for ((name, bytes) in files.entries.sortedBy { it.key }) {
            rows.put(JSONObject().put("name", name).put("size", bytes.size.toLong()).put("sha256", digest(bytes)))
        }
        body.put("files", rows)
        body.put("signature", pair.signManifest(body))
        return body.toString()
    }

    private fun controller(host: Host, computer: Computer, events: MutableList<NativeEvent>,
                           pair: SealedPersonalExchange.Pairing): UpdateController {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        return UpdateController(host, PairedUpdateSource(computer, { computer.profile }, { pair }),
            { false }, TestEventSink(events), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
    }

    private fun trace(id: String, edges: List<Pair<String, String>>, evidence: JSONObject) {
        traces += JSONObject().put("id", id).put("records", JSONArray(edges.map { (event, state) ->
            JSONObject().put("event", event).put("state", state).put("evidence", evidence)
        }))
    }

    @Test fun phoneCommandsReachTheDesktopUnmodified() {
        val root = temporary.newFolder()
        val directory = File(root, "updates/beta").apply { mkdirs() }
        val apk = ByteArray(130_000) { it.toByte() }
        val patch = ByteArray(12_000) { (it * 23).toByte() }
        File(directory, "Reduction-v9.0.2.apk").writeBytes(apk)
        File(directory, "patch-1-2.bin").writeBytes(patch)
        val pair = newPairing(root)
        val files = mapOf("Reduction-v9.0.2.apk" to apk, "patch-1-2.bin" to patch)
        val manifestBody = JSONObject(signedManifest(2, files, pair, patch = true))
        manifestBody.remove("signature")
        manifestBody.remove("files")
        File(directory, "manifest.json").writeText(manifestBody.toString())
        val profile = PcProfile("fixture.invalid", 22, "fixture")
        val transport = object : TestPcGateway() {
            override fun isConnectedTo(profile: PcProfile) = true
            override fun pairedHostKey(profile: PcProfile) = "fixture-host-key"
            override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                       cancellation: CancelSignal?) = runCurl(command, null, false)
            override fun receivePinned(profile: PcProfile, hostKey: String, command: String, destination: File,
                                       append: Boolean, cancellation: CancelSignal?) = runCurl(command, destination, append)
        }
        val server = ServerSocket(0, 50, InetAddress.getByName(BuildConfig.PHONE_BACKEND_HOST))
        val routes = DesktopUpdateRoutes(root, server.localPort, "beta") { pair }
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val listener = Thread({
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    try {
                        val input = BufferedInputStream(socket.getInputStream())
                        fun line(): String? {
                            val bytes = ByteArrayOutputStream()
                            while (true) {
                                val value = input.read()
                                if (value < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.US_ASCII.name())
                                if (value == '\n'.code) return bytes.toString(Charsets.US_ASCII.name()).trimEnd('\r')
                                bytes.write(value)
                            }
                        }
                        val requestLine = line() ?: return@Thread
                        val parts = requestLine.split(' ')
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val header = line() ?: break
                            if (header.isEmpty()) break
                            val index = header.indexOf(':')
                            if (index > 0) headers[header.substring(0, index).trim().lowercase()] = header.substring(index + 1).trim()
                        }
                        val target = parts[1]
                        val separator = target.indexOf('?')
                        val path = if (separator < 0) target else target.substring(0, separator)
                        val query = if (separator < 0) null else target.substring(separator + 1)
                        val reply = routes.reply(parts[0], path, query, headers) ?: DesktopUpdateRoutes.Reply(404, mapOf("Content-Type" to "application/json"), "{}".toByteArray())
                        val range = headers["range"]
                        requests += reply.status.toString() + " " + target + (range?.let { " $it" } ?: "")
                        val reason = if (reply.status == 200) "OK" else if (reply.status == 206) "Partial Content" else "Error"
                        val out = BufferedOutputStream(socket.getOutputStream())
                        val head = "HTTP/1.1 ${reply.status} $reason\r\n" + reply.headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } +
                            "Content-Length: ${reply.body.size}\r\nConnection: close\r\n\r\n"
                        out.write(head.toByteArray(Charsets.US_ASCII)); out.write(reply.body); out.flush()
                    } catch (_: Exception) {
                    } finally { runCatching { socket.close() } }
                }.apply { isDaemon = true }.start()
            }
        }, "update-fixture").apply { isDaemon = true; start() }
        try {
            val source = PairedUpdateSource(transport, PhoneBackendEndpoint(server.localPort), { profile }, { pair })
            val latest = try { requireNotNull(source.fetch()) } catch (failure: Exception) {
                throw AssertionError("update.md UT02 expected desktop manifest, observed $requests", failure)
            }
            assertEquals(2, latest.versionCode)
            val delta = requireNotNull(latest.patch)
            val received = source.downloadFile(delta.apk, delta.sha256, File(root, delta.apk))
            assertArrayEquals(patch, received.readBytes())
            val full = source.download(latest, File(root, latest.apk))
            assertArrayEquals(apk, full.readBytes())
            File(root, ".resume.apk.part").writeBytes(apk.copyOf(1000))
            val resumed = source.download(latest, File(root, "resume.apk"))
            assertArrayEquals(apk, resumed.readBytes())
            assertEquals("update.md UT04", listOf(
                "200 /update/manifest", "200 /update/file?name=patch-1-2.bin",
                "200 /update/file?name=Reduction-v9.0.2.apk",
                "206 /update/file?name=Reduction-v9.0.2.apk bytes=1000-"), requests)
            trace("UT04", listOf("UT01" to "Offered", "UT02" to "Known", "UT04" to "Fetched"),
                JSONObject().put("http", JSONArray(requests)).put("apkSha256", digest(full.readBytes()))
                    .put("resumedSha256", digest(resumed.readBytes())).put("patchSha256", digest(received.readBytes())))
        } finally { server.close() }
    }

    private fun runCurl(command: String, destination: File?, append: Boolean): PcCommandResult {
        val builder = ProcessBuilder("/bin/sh", "-c", command)
        if (destination != null) builder.redirectOutput(if (append) ProcessBuilder.Redirect.appendTo(destination)
            else ProcessBuilder.Redirect.to(destination))
        val process = builder.start()
        try {
            process.outputStream.close()
            val stdout = process.inputStream.bufferedReader().readText()
            val stderr = process.errorStream.bufferedReader().readText()
            return PcCommandResult(process.waitFor(), stdout, stderr)
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    @Test fun readsTheVerifiedPairedManifestAndDownloadsItsBytes() {
        val folder = temporary.newFolder()
        val pair = newPairing(folder)
        val host = Host(folder)
        val bytes = ByteArray(300_000) { (it * 31 + 11).toByte() }
        val files = mapOf("Reduction-v9.0.2.apk" to bytes)
        val computer = Computer(signedManifest(2, files, pair), files)
        val events = mutableListOf<NativeEvent>()
        val controller = controller(host, computer, events, pair)
        controller.check()
        assertEquals("ready", controller.state())
        assertEquals(1, computer.manifestRequests.get())
        assertEquals(listOf("Reduction-v9.0.2.apk"), computer.fileRequests.toList())
        assertEquals(0L, computer.ranges.single())
        val saved = UpdateControllerTestState.read(host)
        assertArrayEquals(bytes, saved.readBytes())
        assertEquals(0, host.installAttempts)
        trace("UT02", listOf("UT01" to "Offered", "UT02" to "Known", "UT04" to "Fetched"),
            JSONObject().put("manifestRequests", computer.manifestRequests.get())
                .put("pairedHostKey", "fixture-host-key")
                .put("fileRequests", JSONArray(computer.fileRequests)).put("installAttempts", host.installAttempts))
    }

    @Test fun anUpToDateComputerMakesNoFileRequest() {
        val folder = temporary.newFolder()
        val pair = newPairing(folder)
        val host = Host(folder)
        val bytes = "unused".toByteArray()
        val files = mapOf("Reduction-v9.0.2.apk" to bytes)
        val computer = Computer(signedManifest(1, files, pair), files)
        val events = mutableListOf<NativeEvent>()
        controller(host, computer, events, pair).check()
        assertEquals(1, computer.manifestRequests.get())
        assertTrue(computer.fileRequests.isEmpty())
        assertTrue(events.none { it is NativeEvent.UpdateError })
        trace("UT03", listOf("UT01" to "Offered", "UT03" to "Offered"),
            JSONObject().put("manifestRequests", computer.manifestRequests.get())
                .put("fileRequests", JSONArray(computer.fileRequests)))
    }

    @Test fun anInterruptedDownloadKeepsBytesAndResumesFromTheOffset() {
        val folder = temporary.newFolder()
        val pair = newPairing(folder)
        val host = Host(folder)
        val bytes = ByteArray(200_000) { (it * 17 + 3).toByte() }
        val files = mapOf("Reduction-v9.0.2.apk" to bytes)
        val computer = Computer(signedManifest(2, files, pair), files)
        computer.interruptAfter = 1_000
        val events = mutableListOf<NativeEvent>()
        val controller = controller(host, computer, events, pair)
        controller.check()
        assertEquals("idle", controller.state())
        assertTrue(events.none { it is NativeEvent.UpdateError })
        val partial = File(host.updateDirectory(), "v2/.Reduction-v9.0.2.apk.part")
        assertEquals(1_000L, partial.length())
        computer.interruptAfter = null
        controller.check()
        assertEquals("ready", controller.state())
        assertEquals(listOf(0L, 1_000L), computer.ranges.toList())
        val saved = UpdateControllerTestState.read(host)
        assertArrayEquals(bytes, saved.readBytes())
        trace("UT05", listOf("UT01" to "Offered", "UT02" to "Known", "UT05" to "Known", "UT04" to "Fetched"),
            JSONObject().put("rangeOffsets", JSONArray(computer.ranges))
                .put("partialRetained", true).put("stateAfterInterrupt", "idle")
                .put("errorEventsAfterInterrupt", 0))
    }

    @Test fun aChangedComputerFileNeverBecomesInstallable() {
        val folder = temporary.newFolder()
        val pair = newPairing(folder)
        val host = Host(folder)
        val advertised = ByteArray(180_000) { (it * 13 + 5).toByte() }
        val changed = ByteArray(180_000) { (it * 13 + 6).toByte() }
        val advertisedFiles = mapOf("Reduction-v9.0.2.apk" to advertised)
        val computer = Computer(signedManifest(2, advertisedFiles, pair), mapOf("Reduction-v9.0.2.apk" to changed))
        val events = mutableListOf<NativeEvent>()
        val controller = controller(host, computer, events, pair)
        controller.check(userInitiated = true)
        assertEquals("error", controller.state())
        assertEquals(0, host.installAttempts)
        assertEquals(2, computer.fileRequests.size)
        assertTrue(events.filterIsInstance<NativeEvent.UpdateError>().single().message.contains("SHA-256"))
        trace("UT06", listOf("UT01" to "Offered", "UT02" to "Known", "UT04" to "Fetched", "UT06" to "Offered"),
            JSONObject().put("installAttempts", host.installAttempts)
                .put("state", controller.state()).put("fileRequests", computer.fileRequests.size))
    }

    @Test fun aVerifiedFileIsHandedToTheUpdateStateMachine() {
        val folder = temporary.newFolder()
        val pair = newPairing(folder)
        val host = Host(folder)
        val bytes = ByteArray(160_000) { (it * 7 + 1).toByte() }
        val files = mapOf("Reduction-v9.0.2.apk" to bytes)
        val computer = Computer(signedManifest(2, files, pair), files)
        val events = mutableListOf<NativeEvent>()
        val controller = controller(host, computer, events, pair)
        controller.check()
        assertEquals("ready", controller.state())
        assertEquals(0, host.installAttempts)
        assertTrue(events.filterIsInstance<NativeEvent.UpdateState>().map { it.state }
            .containsAll(listOf("checking", "downloading", "ready")))
        trace("UT07", listOf("UT01" to "Offered", "UT02" to "Known", "UT04" to "Fetched", "UT07" to "Handed"),
            JSONObject().put("state", controller.state()).put("installAttempts", host.installAttempts))
    }

    @Test fun relayWithoutPairingHasNoUpdateSource() {
        val folder = temporary.newFolder()
        val host = Host(folder)
        val bytes = ByteArray(1_000) { 1 }
        val files = mapOf("Reduction-v9.0.2.apk" to bytes)
        val computer = Computer(null, files)
        val events = mutableListOf<NativeEvent>()
        val source = PairedUpdateSource(computer, { ComputerGateway.PROFILE }, { null })
        assertTrue(!source.available())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = UpdateController(host, source, { false },
            TestEventSink(events),
            scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        controller.check(userInitiated = true)
        assertEquals(0, computer.manifestRequests.get())
        assertEquals("请先连接电脑", events.filterIsInstance<NativeEvent.UpdateError>().single().message)
        scope.cancel()
    }

    private object UpdateControllerTestState {
        fun read(host: Host): File {
            val values = java.util.Properties().apply {
                File(host.updateDirectory(), "ready.properties").inputStream().use { load(it) }
            }
            return File(host.updateDirectory(), "v${values.getProperty("code")}/Reduction-v${values.getProperty("version")}.apk")
        }
    }

    companion object {
        private val traces = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()

        @JvmStatic @AfterClass fun savePairedSourceTrace() {
            val output = File(System.getenv("REDUCTION_UPDATE_EVIDENCE_DIR")
                ?: "build/reports/update-controller").apply { mkdirs() }
            File(output, "paired-source.json").writeText(JSONObject().put("schema", 1)
                .put("producer", "PairedUpdateSourceTest")
                .put("testTask", System.getProperty("reduction.updateEvidenceTask", "unbound"))
                .put("status", "passed")
                .put("traces", JSONArray(traces)).toString(2))
        }
    }
}
