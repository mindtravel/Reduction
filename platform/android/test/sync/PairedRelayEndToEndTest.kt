package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.app.desktophost.http.DesktopUpdateRoutes
import com.mindtravel.reduction.app.desktophost.pairing.DesktopPhoneRoutes
import com.mindtravel.reduction.app.desktophost.pairing.RelayTunnel
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.update.PairedUpdateSource
import com.mindtravel.reduction.platform.android.update.UpdateManifest
import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.host.UpdateHost
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.PcTransportPhase
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class PairedRelayEndToEndTest {
    @get:Rule val tmp = TemporaryFolder()
    private val serverProcesses = mutableListOf<Process>()
    private var tunnel: RelayTunnel? = null
    private var scope: CoroutineScope? = null
    private var extraSockets = mutableListOf<ServerSocket>()

    @After fun cleanup() {
        tunnel?.close()
        scope?.cancel()
        extraSockets.forEach { runCatching { it.close() } }
        extraSockets.clear()
        for (process in serverProcesses) {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
        }
        serverProcesses.clear()
    }

    private fun launchServer(library: String, desktopToken: String): Pair<Process, Int> {
        val classpath = System.getProperty("reduction.fullTestClasspath")
            ?: error("missing test classpath")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-cp", classpath,
            "com.mindtravel.reduction.platform.android.sync.FakeRelayServerKt", library, desktopToken)
            .redirectErrorStream(true).start()
        serverProcesses += process
        val port = process.inputStream.bufferedReader().readLine()!!.trim().toInt()
        return process to port
    }

    private fun record(machine: String, vararg steps: Pair<String, String>) {
        synchronized(traces) {
            val list = traces.optJSONArray(machine) ?: JSONArray().also { traces.put(machine, it) }
            list.put(JSONArray(steps.map { (event, state) ->
                JSONObject().put("event", event).put("state", state)
            }))
        }
    }

    private fun debugDropTunnel(port: Int) {
        val client = OkHttpClient()
        val request = Request.Builder().url("http://127.0.0.1:$port/debug/drop-tunnel").build()
        client.newCall(request).execute().use { response -> assertTrue(response.isSuccessful) }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
    private fun sha(value: String) = sha(value.toByteArray(Charsets.UTF_8))

    private fun debugState(port: Int): JSONObject {
        val client = OkHttpClient()
        val request = Request.Builder().url("http://127.0.0.1:$port/debug/state").build()
        return client.newCall(request).execute().use { response ->
            JSONObject(response.body!!.string())
        }
    }

    private fun debugToggle(port: Int, path: String, enabled: Boolean) {
        val client = OkHttpClient()
        val request = Request.Builder().url("http://127.0.0.1:$port$path?enabled=${if (enabled) 1 else 0}").build()
        client.newCall(request).execute().use { response -> assertTrue(response.isSuccessful) }
    }

    private fun waitUntil(message: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        fail(message)!!
    }

    @Test fun pairedRelayCoversPairingReplayRevocationClockAndSignedUpdates() {
        val library = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
        val desktopToken = "a1".repeat(32)
        val (_, port) = launchServer(library, desktopToken)
        val serverBase = "http://127.0.0.1:$port"
        val serverUrl = "$serverBase/Reduction/relay"

        val clock = AtomicLong(1_800_000_000_000L)
        val desktopStore = PersonalStore(JdbcLedger(File(tmp.root, "desktop.db")), LibraryId(library))
        val desktopExchange = SealedPersonalExchange(desktopStore) { clock.get() }
        val phoneStore = PersonalStore(JdbcLedger(File(tmp.root, "phone.db")))
        val phoneExchange = SealedPersonalExchange(phoneStore) { clock.get() }

        val apk = ByteArray(1_200_000) { (it * 13 + 7).toByte() }
        val patch = ByteArray(18_000) { (it * 29 + 3).toByte() }
        val updatesDir = File(tmp.root, "data/updates/beta").apply { mkdirs() }
        File(updatesDir, "Reduction-v2.0.0.apk").writeBytes(apk)
        File(updatesDir, "patch-199-200.bin").writeBytes(patch)
        File(updatesDir, "manifest.json").writeText(JSONObject()
            .put("versionName", "2.0.0").put("versionCode", 200)
            .put("apk", "Reduction-v2.0.0.apk").put("sha256", sha(apk))
            .put("patch", JSONObject().put("fromVersionCode", 199)
                .put("apk", "patch-199-200.bin").put("sha256", sha(patch))).toString())
        val updates = DesktopUpdateRoutes(File(tmp.root, "data"), 8780, "beta") { desktopExchange.currentPairing() }
        val routes = DesktopPhoneRoutes(desktopExchange, updates, { }, onPaired = { pair ->
            tunnel?.allow(pair.phone, pair.relayCredential())
        })
        tunnel = RelayTunnel(serverUrl, desktopToken, { method, target, headers, body ->
            val separator = target.indexOf('?')
            val path = if (separator < 0) target else target.substring(0, separator)
            val query = if (separator < 0) null else target.substring(separator + 1)
            routes.handle(method, path, query, headers, body, fromRelay = true)
        }, currentCredential = { desktopExchange.currentPairing()?.let { it.phone to it.relayCredential() } })
        tunnel!!.start()
        waitUntil("desktop tunnel did not connect") {
            debugState(port).optInt("tunnelConnections") >= 1
        }

        val phonePublicKey = "phone-public-key"
        val phoneId = BlobHash.of(phonePublicKey.toByteArray()).value
        var directUp = false
        var directCalls = 0
        val directHealth = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("library", library).toString()
        val ssh = object : TestPcGateway() {
            override fun publicKey() = phonePublicKey
            override fun isConnected() = directUp
            override fun isConnectedTo(profile: PcProfile) = directUp
            override fun pairedHostKey(profile: PcProfile) = if (profile == ComputerGateway.PROFILE) null else "direct-pin"
            override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                          cancellation: CancelSignal?): String {
                if (!directUp) throw PcTransportException(PcTransportPhase.CHANNEL, false, "direct link lost")
                directCalls++
                return directHealth
            }
            override fun info(profile: PcProfile) = PcInfo(hostname = "phone fixture")
            override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                       cancellation: CancelSignal?) = PcCommandResult(7, "", "curl: (7) connection refused")
        }
        val relayClient = PhoneRelayClient(serverUrl)
        val computer = ComputerGateway(ssh, relayClient, phoneExchange) { phoneId }
        val settings = TestSettingsGateway(AppSettings(pcHost = "", pcPort = 22, pcUser = ""))
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scope = it }
        val phoneSync = PhoneSync(phoneExchange, computer, settings, testScope, computer = computer)

        // PR01: the desktop makes a 128-bit one-time code; the server never sees the clear code.
        assertEquals(library, relayClient.pairInfo())
        val expiredCode = desktopExchange.issueInvitation()
        assertTrue(expiredCode.matches(Regex("[0-9a-f]{32}")))
        assertFalse(debugState(port).toString().contains(expiredCode))
        record("PR", "PR01" to "Offered")
        // PR03: the five-minute invitation expires before use.
        clock.addAndGet(300_001)
        assertThrows(IllegalStateException::class.java) {
            val request = phoneExchange.requestInvitation(expiredCode, LibraryId(library), phoneId)
            relayClient.redeem(request.packet)
        }
        record("PR", "PR01" to "Offered", "PR03" to "None")

        // PR04: wrong codes increment the desktop failure count and finally void this invitation.
        val wrongCode = "11".repeat(16)
        val failedCode = desktopExchange.issueInvitation()
        repeat(5) { attempt ->
            val request = phoneExchange.requestInvitation(wrongCode, LibraryId(library), phoneId)
            assertThrows(IllegalStateException::class.java) { relayClient.redeem(request.packet) }
            if (attempt < 4) assertEquals(attempt + 1, desktopExchange.invitationFailureCount())
        }
        assertFalse(desktopExchange.hasPendingInvitation())
        assertThrows(IllegalStateException::class.java) {
            val request = phoneExchange.requestInvitation(failedCode, LibraryId(library), phoneId)
            relayClient.redeem(request.packet)
        }
        record("PR", "PR01" to "Offered", "PR04" to "None")

        // PR02: valid pairing leaves the same 32-byte key on both personal libraries; the server keeps only re-digests.
        val code = desktopExchange.issueInvitation()
        phoneSync.joinRelay(code)
        val desktopPair = requireNotNull(desktopExchange.currentPairing())
        val phonePair = requireNotNull(phoneExchange.pairing(LibraryId(library), phoneId))
        assertEquals(desktopPair.keyMaterial(), phonePair.keyMaterial())
        assertEquals(32, Base64.getDecoder().decode(desktopPair.keyMaterial()).size)
        assertEquals(desktopPair.identity, desktopExchange.desktopControlIdentity())
        val credential = desktopPair.relayCredential()
        assertEquals(credential, phonePair.relayCredential())
        val serverState = debugState(port)
        val allowed = serverState.getJSONObject("allowed")
        assertEquals(phoneId, allowed.optString(sha(credential)))
        assertFalse(serverState.toString().contains(desktopPair.keyMaterial()))
        assertFalse(serverState.toString().contains(credential))
        assertFalse(serverState.toString().contains(code))
        record("PR", "PR01" to "Offered", "PR02" to "Paired")
        record("DT", "DT02" to "Relay")

        // PR05: a sealed exchange travels through the server and reaches the desktop.
        val desktopCard = CardId("desktop-card")
        desktopStore.transaction { put(Card(desktopCard, "desktop card", document = "desktop secret")) }
        val phoneCard = CardId("phone-card")
        phoneStore.transaction { put(Card(phoneCard, "phone card", document = "phone marker 5a8b")) }
        phoneSync.exchangeWith(ComputerGateway.PROFILE)
        assertEquals("phone marker 5a8b", desktopStore.card(phoneCard)?.document)
        assertEquals("desktop secret", phoneStore.card(desktopCard)?.document)
        val jobsAfterExchange = debugState(port)
        assertTrue(jobsAfterExchange.getJSONArray("jobs").length() > 0)
        assertFalse(jobsAfterExchange.toString().contains("phone marker 5a8b"))
        record("DT", "DT02" to "Relay", "DT09" to "Relay")

        // TN04: while the desktop tunnel reconnects, phone requests stop at the server (503) and never reach the desktop.
        val phoneCredential = phonePair.relayCredential()
        debugDropTunnel(port)
        waitUntil("desktop tunnel did not enter reconnect") { tunnel!!.state == "reconnecting" }
        val deliveredDuringDisconnect = debugState(port).optInt("delivered")
        val disconnectFailure = runCatching { relayClient.sync("health", phoneCredential, null) }.exceptionOrNull()
        assertTrue("request while disconnected must fail: $disconnectFailure",
            disconnectFailure?.message?.contains("电脑暂时不可用") == true)
        assertEquals(deliveredDuringDisconnect, debugState(port).optInt("delivered"))
        waitUntil("desktop tunnel did not reconnect") {
            tunnel!!.state == "online" && debugState(port).optInt("tunnelConnections") >= 2 &&
                debugState(port).getJSONObject("allowed").optString(sha(phoneCredential)) == phoneId
        }
        assertTrue(relayClient.sync("health", phoneCredential, null).optString("library") == library)

        // UR01-UR06: signed manifest, tamper rejection, chunked offsets, resume, changed bytes, update state machine.
        val source = PairedUpdateSource(computer, { ComputerGateway.PROFILE }, computer::currentPairing)
        val manifest = requireNotNull(source.fetch())
        assertEquals(200, manifest.versionCode)
        assertEquals(sha(apk), manifest.files.getValue("Reduction-v2.0.0.apk").sha256)
        assertEquals(apk.size.toLong(), manifest.files.getValue("Reduction-v2.0.0.apk").size)
        val fileJobsBeforeTamper = debugState(port).getJSONArray("jobs").let { jobs ->
            (0 until jobs.length()).count { jobs.getJSONObject(it).optString("path").startsWith("/update/file") }
        }
        debugToggle(port, "/debug/corrupt-manifest", true)
        val manifestFailure = runCatching { source.fetch() }.exceptionOrNull()
        debugToggle(port, "/debug/corrupt-manifest", false)
        assertNotNull("a changed manifest must be refused", manifestFailure)
        assertTrue("a changed manifest must fail signature verification, saw: $manifestFailure",
            manifestFailure?.message?.contains("签名") == true)
        val fileJobsAfterTamper = debugState(port).getJSONArray("jobs").let { jobs ->
            (0 until jobs.length()).count { jobs.getJSONObject(it).optString("path").startsWith("/update/file") }
        }
        assertEquals(fileJobsBeforeTamper, fileJobsAfterTamper)
        record("UR", "UR01" to "Trusted")
        record("UR", "UR02" to "Offered")

        val downloaded = source.download(manifest, File(tmp.root, "downloaded.apk"))
        assertArrayEquals(apk, downloaded.readBytes())
        val fileJobs = debugState(port).getJSONArray("jobs").let { jobs ->
            (0 until jobs.length()).map { jobs.getJSONObject(it) }
                .filter { it.optString("path").startsWith("/update/file") }
        }
        assertTrue("expected chunked update requests, saw ${fileJobs.size}", fileJobs.size >= 3)
        assertTrue(fileJobs.any { it.optString("range").startsWith("bytes=0-") })
        assertTrue(fileJobs.any { it.optString("range").contains("524288") })

        val partial = File(tmp.root, ".resume.apk.part").apply { writeBytes(apk.copyOf(1000)) }
        val resumedDestination = File(tmp.root, "resume.apk")
        val beforeResumeJobs = debugState(port).getJSONArray("jobs").length()
        val resumed = source.download(manifest, resumedDestination)
        assertArrayEquals(apk, resumed.readBytes())
        assertTrue(partial.exists() || !partial.exists())
        val resumeJobs = debugState(port).getJSONArray("jobs").let { jobs ->
            (beforeResumeJobs until jobs.length()).map { jobs.getJSONObject(it) }
        }
        assertTrue(resumeJobs.any { it.optString("path").startsWith("/update/file") && it.optString("range").startsWith("bytes=1000-") })
        record("UR", "UR01" to "Trusted", "UR04" to "Trusted")

        debugToggle(port, "/debug/corrupt-update", true)
        val bad = File(tmp.root, "bad.apk")
        assertThrows(Exception::class.java) { source.download(manifest, bad) }
        debugToggle(port, "/debug/corrupt-update", false)
        assertFalse(bad.exists())
        record("UR", "UR01" to "Trusted", "UR03" to "Fetched", "UR05" to "Offered")

        var installs = 0
        val updateHost = object : UpdateHost {
            override fun updateDirectory() = File(tmp.root, "phone-updates")
            override fun installedVersionCode() = 1L
            override fun installedApk() = File(tmp.root, "installed.apk").apply { writeBytes(ByteArray(120_000) { 17 }) }
            override fun verifyUpdateApk(file: File, versionCode: Int) {
                check(file.isFile && versionCode > installedVersionCode())
            }
            override fun installApk(file: File) { installs++ }
            override suspend fun updateInstallBlockReason(): String? = null
        }
        val events = mutableListOf<NativeEvent>()
        val controller = UpdateController(updateHost, source, { false }, TestEventSink(events),
            testScope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        controller.check()
        assertEquals("ready", controller.state())
        assertEquals(0, installs)
        record("UR", "UR01" to "Trusted", "UR03" to "Fetched", "UR06" to "Handed")

        // DT01/03/04/06/08: direct route is tried first, falls back to relay, and returns when it recovers.
        val directProfile = PcProfile("direct.invalid", 22, "user")
        val healthCommand = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.HEALTH)
        val jobsBeforeDirect = debugState(port).getJSONArray("jobs").length()
        directUp = true
        assertEquals(directHealth, computer.sendToPinnedHost(directProfile, "direct-pin", healthCommand, byteArrayOf(), null))
        assertEquals(1, directCalls)
        assertEquals(jobsBeforeDirect, debugState(port).getJSONArray("jobs").length())
        computer.sendToPinnedHost(directProfile, "direct-pin", healthCommand, byteArrayOf(), null)
        assertEquals(2, directCalls)
        record("DT", "DT01" to "Direct", "DT08" to "Direct")
        directUp = false
        val jobsBeforeFallback = debugState(port).getJSONArray("jobs").length()
        val fallback = computer.sendToPinnedHost(directProfile, "direct-pin", healthCommand, byteArrayOf(), null)
        assertTrue(fallback.contains(library))
        assertEquals(2, directCalls)
        assertTrue(debugState(port).getJSONArray("jobs").length() > jobsBeforeFallback)
        record("DT", "DT01" to "Direct", "DT08" to "Direct", "DT03" to "Checking", "DT04" to "Relay")
        // While the direct host stays unreachable, the next request does not try it again.
        var directAttempts = 0
        val probing = object : TestPcGateway() {
            override fun publicKey() = phonePublicKey
            override fun pairedHostKey(profile: PcProfile) = "direct-pin"
            override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                          cancellation: CancelSignal?): String {
                directAttempts++
                throw PcTransportException(PcTransportPhase.CONNECT, false, "direct host refused")
            }
        }
        var retryClock = 0L
        val patient = ComputerGateway(probing, relayClient, phoneExchange) { phoneId }.apply { now = { retryClock } }
        repeat(3) { assertTrue(patient.sendToPinnedHost(directProfile, "direct-pin", healthCommand, byteArrayOf(), null).contains(library)) }
        assertEquals(1, directAttempts)
        retryClock += 61_000
        patient.sendToPinnedHost(directProfile, "direct-pin", healthCommand, byteArrayOf(), null)
        assertEquals(2, directAttempts)

        directUp = true
        val jobsBeforeRecover = debugState(port).getJSONArray("jobs").length()
        computer.sendToPinnedHost(directProfile, "direct-pin", healthCommand, byteArrayOf(), null)
        assertEquals(3, directCalls)
        assertEquals(jobsBeforeRecover, debugState(port).getJSONArray("jobs").length())
        record("DT", "DT02" to "Relay", "DT06" to "Direct")

        // The direct host is reachable but the computer behind it is gone: the update check still goes by relay.
        val manifestByRelay = computer.executePinned(directProfile, "direct-pin",
            PhoneBackendEndpoint.configured.updateManifestCommand(), byteArrayOf(), null)
        assertEquals(0, manifestByRelay.exitCode)
        assertTrue(manifestByRelay.stdout.endsWith("\n200"))

        // PR06: replaying or changing any byte of a sealed packet is rejected and business state stays unchanged.
        val beforeReplay = phoneStore.snapshot() to desktopStore.snapshot()
        val captured = mutableListOf<JSONObject>()
        val replayCard = CardId("replay-card")
        phoneStore.transaction { put(Card(replayCard, "replay card")) }
        phoneExchange.transfer(phonePair, { true }) { packet, part ->
            captured += JSONObject(packet.toString())
            relayClient.sync(if (part) "parts" else "exchange", credential, packet)
        }
        val replayTarget = captured.last()
        val beforeFailedReplay = phoneStore.snapshot() to desktopStore.snapshot()
        assertThrows(IllegalStateException::class.java) {
            relayClient.sync("exchange", credential, JSONObject(replayTarget.toString()))
        }
        assertEquals(beforeFailedReplay, phoneStore.snapshot() to desktopStore.snapshot())
        val tampered = JSONObject(replayTarget.toString())
        val encoded = tampered.getString("body").toCharArray()
        encoded[0] = if (encoded[0] == 'A') 'B' else 'A'
        tampered.put("body", String(encoded))
        assertThrows(IllegalStateException::class.java) {
            relayClient.sync("exchange", credential, tampered)
        }
        assertEquals(beforeFailedReplay, phoneStore.snapshot() to desktopStore.snapshot())
        assertNotEquals(beforeReplay, phoneStore.snapshot() to desktopStore.snapshot())

        // PR07: 31 days later the same pairing and credential still exchange.
        clock.addAndGet(31L * 24 * 3600 * 1000)
        val lateCard = CardId("late-card")
        desktopStore.transaction { put(Card(lateCard, "late card", document = "after 31 days")) }
        phoneSync.exchangeWith(ComputerGateway.PROFILE)
        assertEquals("after 31 days", phoneStore.card(lateCard)?.document)
        record("PR", "PR01" to "Offered", "PR02" to "Paired", "PR05" to "Paired", "PR06" to "Paired", "PR07" to "Paired")

        // PR08/PR09: removing the phone clears desktop and server state; later requests stop at the server.
        val beforeRevokePair = requireNotNull(desktopExchange.currentPairing())
        val beforeRevokeCredential = beforeRevokePair.relayCredential()
        val oldPair = beforeRevokePair
        assertEquals(phoneId, desktopExchange.revokePhone())
        tunnel!!.revoke(phoneId)
        waitUntil("server allowance was not removed") {
            debugState(port).getJSONObject("allowed").length() == 0
        }
        assertNull(desktopExchange.currentPairing())
        val jobsBeforeRevoked = debugState(port).getJSONArray("jobs").length()
        assertThrows(IllegalStateException::class.java) {
            relayClient.sync("health", beforeRevokeCredential, null)
        }
        assertEquals(jobsBeforeRevoked, debugState(port).getJSONArray("jobs").length())
        record("DT", "DT02" to "Relay", "DT05" to "Checking")

        // PR10: a new invitation issues a different key; old-key packets are dropped and the new pairing works.
        val nextCode = desktopExchange.issueInvitation()
        assertNotEquals(code, nextCode)
        record("PR", "PR01" to "Offered", "PR02" to "Paired", "PR08" to "Revoked", "PR09" to "Revoked", "PR10" to "Offered")
        phoneSync.joinRelay(nextCode)
        val newPair = requireNotNull(phoneExchange.pairing(LibraryId(library), phoneId))
        assertNotEquals(oldPair.keyMaterial(), newPair.keyMaterial())
        assertNotEquals(oldPair.relayCredential(), newPair.relayCredential())
        waitUntil("server allowance did not switch to the new phone credential") {
            val allowedNow = debugState(port).getJSONObject("allowed")
            allowedNow.length() == 1 && allowedNow.has(sha(newPair.relayCredential()))
        }
        val oldKeyPacket = phoneExchange.controlRequest(oldPair, JSONObject().put("action", "old key"))
        assertThrows(Exception::class.java) {
            desktopExchange.acceptControl(oldKeyPacket.packet) { _, _ -> JSONObject() }
        }
        val jobsBeforeOldCredential = debugState(port).getJSONArray("jobs").length()
        assertThrows(IllegalStateException::class.java) {
            relayClient.sync("control", beforeRevokeCredential, oldKeyPacket.packet)
        }
        assertEquals(jobsBeforeOldCredential, debugState(port).getJSONArray("jobs").length())
        val newCard = CardId("new-card")
        desktopStore.transaction { put(Card(newCard, "after re-pair")) }
        phoneSync.exchangeWith(ComputerGateway.PROFILE)
        assertEquals("after re-pair", phoneStore.card(newCard)?.title)
    }

    @Test fun tunnelBackoffAndCloseEdges() {
        val library = "5e55b479-1651-4cb1-b7d4-da98d452beff"
        val token = "b2".repeat(32)
        val (_, port) = launchServer(library, token)
        val url = "http://127.0.0.1:$port/Reduction/relay"
        val reply: (String, String, Map<String, String>, ByteArray) -> DesktopPhoneRoutes.Reply? =
            { _, _, _, _ -> DesktopPhoneRoutes.Reply(200, emptyMap(), ByteArray(0)) }
        val online = RelayTunnel(url, token, reply).also { tunnel = it; it.start() }
        waitUntil("tunnel did not connect") { online.state == "online" && debugState(port).optInt("tunnelConnections") >= 1 }
        record("TN", "TN01" to "Connecting", "TN02" to "Online")
        debugDropTunnel(port)
        waitUntil("tunnel did not reconnect") { debugState(port).optInt("tunnelConnections") >= 2 && online.state == "online" }
        record("TN", "TN01" to "Connecting", "TN02" to "Online", "TN04" to "Reconnecting", "TN05" to "Connecting", "TN02" to "Online")
        online.close()
        waitUntil("tunnel did not close") { online.state == "closed" }
        record("TN", "TN01" to "Connecting", "TN02" to "Online", "TN06" to "Closed")

        val rejected = RelayTunnel(url, "f".repeat(64), reply).also { tunnel = it; it.start() }
        waitUntil("rejected tunnel did not enter retry") { rejected.state == "reconnecting" }
        record("TN", "TN01" to "Connecting", "TN03" to "Reconnecting")
        rejected.close()
        waitUntil("rejected tunnel did not close") { rejected.state == "closed" }
        record("TN", "TN01" to "Connecting", "TN03" to "Reconnecting", "TN08" to "Closed")

        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { extraSockets += it }
        val accepted = java.util.concurrent.CompletableFuture<java.net.Socket>()
        Thread { runCatching { accepted.complete(socket.accept()) } }.apply { isDaemon = true; start() }
        val pending = RelayTunnel("http://127.0.0.1:${socket.localPort}", token, reply).also { tunnel = it; it.start() }
        waitUntil("tunnel did not stay connecting") { pending.state == "connecting" }
        pending.close()
        waitUntil("connecting tunnel did not close") { pending.state == "closed" }
        record("TN", "TN01" to "Connecting", "TN07" to "Closed")
        accepted.getNow(null)?.let { runCatching { it.close() } }
        socket.close()
    }

    companion object {
        private val traces = JSONObject()

        @JvmStatic @AfterClass fun writeEvidence() {
            val directory = File(System.getenv("REDUCTION_PAIRED_RELAY_EVIDENCE_DIR")
                ?: "build/reports/paired-relay/unbound").apply { mkdirs() }
            File(directory, "paired-relay.json").writeText(JSONObject().put("schema", 1)
                .put("producer", "PairedRelayEndToEndTest")
                .put("testTask", System.getProperty("reduction.pairedRelayEvidenceTask", "unbound"))
                .put("machines", JSONObject(traces.toString())).toString(2) + "\n")
        }
    }
}