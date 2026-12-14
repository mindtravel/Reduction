package com.mindtravel.reduction.platform.android.update.ui

import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.platform.android.update.ui.UpdateStateStore
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.host.UpdateHost
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.platform.android.update.UpdateInstaller
import com.mindtravel.reduction.platform.android.update.UpdateManifest
import com.mindtravel.reduction.platform.android.update.UpdateSource
import com.mindtravel.reduction.platform.android.update.UpdateUnavailable
import kotlinx.coroutines.*
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.AfterClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class UpdateControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    internal class Host(private val folder: File) : UpdateHost {
        var installed = 1L
        var installedCount = 0
        var installAttempts = 0
        var block: suspend () -> String? = { null }
        var afterVerify: () -> Unit = {}
        var installationFailure = false
        val old = File(folder, "installed.apk").apply { writeBytes(ByteArray(120_000) { 17 }) }
        override fun updateDirectory() = File(folder, "updates")
        override fun installedApk() = old
        override fun installedVersionCode() = installed
        override fun verifyUpdateApk(file: File, versionCode: Int) {
            check(file.isFile && versionCode > installed)
            afterVerify()
        }
        override fun installApk(file: File) {
            installAttempts++
            if (installationFailure) throw IOException("fixture permission denied")
            check(file.isFile)
            installedCount++
        }
        override suspend fun updateInstallBlockReason() = block()
    }

    internal inner class Fixture(patch: ByteArray? = null, advertised: Int = 2, paired: Boolean = true) : AutoCloseable {
        val folder = temporary.newFolder()
        val sequence = java.util.UUID.randomUUID().toString()
        val host = Host(folder)
        val bytes = ByteArray(120_000) { 34 }
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val events = java.util.concurrent.CopyOnWriteArrayList<NativeEvent>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var assetChecks = 0
        var manifestStatus = 200
        var beforeManifest: () -> Unit = {}
        var onEvent: (NativeEvent) -> Unit = {}
        var available = paired
        private val pairing: SealedPersonalExchange.Pairing = run {
            val phoneId = BlobHash.of("update-controller-phone".toByteArray()).value
            val desktop = PersonalStore(JdbcLedger(File(folder, "desktop.db")))
            val desktopExchange = SealedPersonalExchange(desktop)
            val reply = desktopExchange.pairDirect(JSONObject().put("phone", phoneId).put("library", desktop.libraryId.value))
            SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "phone.db"))))
                .saveDirectPairing(reply, desktop.libraryId, phoneId) { true }
        }
        val manifest = JSONObject().put("versionName", "9.0.2").put("versionCode", advertised)
            .put("apk", "Reduction-v9.0.2.apk").put("sha256", digest(bytes)).apply {
                if (patch != null) put("patch", JSONObject().put("fromVersionCode", 1)
                    .put("apk", "patch-1-2.bin").put("sha256", digest(patch)))
                val files = JSONArray().put(JSONObject().put("name", "Reduction-v9.0.2.apk")
                    .put("size", bytes.size).put("sha256", digest(bytes)))
                if (patch != null) files.put(JSONObject().put("name", "patch-1-2.bin")
                    .put("size", patch.size).put("sha256", digest(patch)))
                put("files", files)
                put("signature", pairing.signManifest(this))
            }
        val computer = object : UpdateSource {
            override fun available() = this@Fixture.available
            override fun fetch(): UpdateManifest? {
                requests += "manifest.json"
                beforeManifest()
                if (manifestStatus == 404) return null
                if (manifestStatus != 200) throw ApiException("更新检查失败（HTTP $manifestStatus）")
                return UpdateManifest.decode(manifest, pairing)
            }
            override fun downloadFile(name: String, expectedSha256: String, destination: File,
                                      onProgress: (Int) -> Unit, minBytes: Long): File {
                requests += name
                if (!available) throw UpdateUnavailable("请先连接电脑")
                val body = when {
                    name.endsWith("patch-1-2.bin") -> checkNotNull(patch)
                    name.endsWith("Reduction-v9.0.2.apk") -> bytes
                    else -> error("Unexpected update request")
                }
                destination.parentFile?.mkdirs()
                destination.writeBytes(body)
                onProgress(100)
                return destination
            }
        }
        fun controller(main: CoroutineDispatcher = Dispatchers.Unconfined,
                       io: CoroutineDispatcher = Dispatchers.Unconfined) =
            UpdateController(host, computer, { assetChecks++; false },
            TestEventSink(events, onEvent = { onEvent(it) }),
            scope, main, io)
        override fun close() { scope.cancel() }
    }

    @Test fun downloadedAndRestoredUpdatesWaitForAnExplicitIdleInstall() {
        Fixture().use { f ->
            val trace = JSONArray()
            fun edge(id: String, state: String) { trace.put(JSONObject().put("event", id).put("state", state)) }
            var controller = f.controller()
            controller.onForeground()
            assertEquals("ready", controller.state())
            assertTrue(f.events.filterIsInstance<NativeEvent.UpdateState>().map { it.state }.containsAll(listOf("checking", "downloading", "ready")))
            edge("U01", "Checking"); edge("U04", "Full"); edge("U09", "Ready")
            assertEquals(0, f.host.installAttempts)
            val saved = UpdateStateStore(f.host.updateDirectory()).read()!!
            assertEquals(digest(f.bytes), UpdateInstaller.sha256(UpdateStateStore(f.host.updateDirectory()).apk(saved)))
            controller.onBackground()
            controller = f.controller()
            controller.onForeground()
            controller.onBackground(); controller.onForeground()
            assertEquals("ready", controller.state())
            assertEquals(1, f.requests.count { it.endsWith(".apk") })
            assertEquals(0, f.host.installAttempts)
            edge("U14", "Ready")

            f.host.block = { "recording or transcription in progress" }
            controller.install()
            assertEquals("ready", controller.state())
            assertEquals(0, f.host.installAttempts)
            edge("U15", "Ready")
            f.host.block = { null }
            f.host.afterVerify = { f.host.block = { "became busy during APK verification" } }
            controller.install()
            assertEquals("ready", controller.state())
            assertEquals(0, f.host.installAttempts)
            edge("U16", "Ready")
            f.host.afterVerify = {}; f.host.block = { null }
            controller.onBackground(); controller.onForeground()
            assertEquals(0, f.host.installAttempts)
            edge("U14", "Ready")
            controller.install()
            assertEquals("installing", controller.state())
            assertEquals(1, f.host.installedCount)
            edge("U11", "Installing")
            controller.onInstallerReturned()
            assertEquals("ready", controller.state())
            edge("U12", "Ready")
            controller.install()
            assertEquals(2, f.host.installedCount)
            edge("U11", "Installing")
            f.host.installed = 2
            controller.onBackground()
            f.controller().check()
            assertNull(UpdateStateStore(f.host.updateDirectory()).read())
            edge("U13", "Installed")
            val output = File(System.getenv("REDUCTION_UPDATE_EVIDENCE_DIR") ?: "build/reports/update-controller").apply { mkdirs() }
            File(output, "controller.json").writeText(JSONObject().put("schema", 1)
                .put("producer", "UpdateControllerTest")
                .put("testTask", System.getProperty("reduction.updateEvidenceTask", "unbound"))
                .put("status", "passed")
                .put("transitions", trace).put("explicitInstallCalls", f.host.installAttempts).toString(2))
        }
    }

    @Test fun failedInstallationKeepsReadyAndNeverRetriesItself() {
        Fixture().use { f ->
            val controller = f.controller(); controller.onForeground()
            f.host.installationFailure = true
            controller.install()
            assertEquals("ready", controller.state())
            assertNotNull(UpdateStateStore(f.host.updateDirectory()).read())
            controller.onBackground(); controller.onForeground()
            assertEquals(1, f.host.installAttempts)
            f.host.installationFailure = false
            controller.install()
            assertEquals(1, f.host.installedCount)
        }
    }

    @Test fun corruptReadyFileCannotReachInstallerAndCanBeDownloadedAgain() {
        Fixture().use { f ->
            val controller = f.controller(); controller.check()
            val store = UpdateStateStore(f.host.updateDirectory())
            store.apk(store.read()!!).writeText("changed after download")
            controller.install()
            assertEquals("error", controller.state())
            assertEquals(0, f.host.installAttempts)
            controller.check()
            assertEquals("ready", controller.state())
            assertEquals(2, f.requests.count { it.endsWith(".apk") })
        }
    }

    @Test fun equalVersionCodeWithDifferentOldBytesFallsBackFromPatchToFullApk() {
        // The patch is valid for the public baseline of all 34s, while the local
        // candidate has the same installed code but contains all 17s.
        val control = compressed(integer(120_000) + integer(0) + integer(0))
        val difference = compressed(ByteArray(120_000))
        val extra = compressed(byteArrayOf())
        // Extra trailing data ensures the transport's production minBytes is exercised.
        val patch = "BSDIFF40".toByteArray() + integer(control.size.toLong()) + integer(difference.size.toLong()) +
            integer(120_000) + control + difference + extra + ByteArray(1_100)
        Fixture(patch).use { f ->
            val before = com.mindtravel.reduction.logging.diagnostics.Logs.since(0).second
            val controller = f.controller(); controller.check()
            assertTrue(com.mindtravel.reduction.logging.diagnostics.Logs.since(before).first.any { it.contains("Update patch rejected: 补丁结果校验失败") })
            assertEquals("ready", controller.state())
            val resources = f.requests.filterNot { it.endsWith("manifest.json") }
            assertEquals(2, resources.size)
            assertTrue(resources[0].endsWith("patch-1-2.bin"))
            assertTrue(resources[1].endsWith("Reduction-v9.0.2.apk"))
            val store = UpdateStateStore(f.host.updateDirectory())
            assertArrayEquals(f.bytes, store.apk(store.read()!!).readBytes())
            assertEquals(0, f.host.installAttempts)
        }
    }

    @Test fun anUpToDateCheckOnlyChecksAssetsAndDoesNotInstall() {
        Fixture(advertised = 1).use { f ->
            val controller = f.controller(); controller.onForeground()
            assertEquals("idle", controller.state())
            assertEquals(1, f.assetChecks)
            assertEquals(0, f.host.installAttempts)
            assertTrue(f.requests.all { it.endsWith("manifest.json") })
        }
    }

    @Test fun manualCurrentChecksReportSuccessForEqualAndLowerChannelCodes() {
        for (installed in listOf(1L, 2L)) Fixture(advertised = 1).use { f ->
            f.host.installed = installed
            val controller = f.controller()
            val id = if (installed == 1L) "manual-equal" else "manual-lower"
            feedback(f, controller, id, manual = true)
            assertEquals("up-to-date", controller.state())
            assertTrue(f.events.none { it is NativeEvent.UpdateError })
            assertEquals(1, f.assetChecks)
            assertEquals(listOf("manifest.json"), f.requests.toList())
            assertEquals(0, f.host.installAttempts)
        }
    }

    @Test fun automaticChecksStayQuietAndManualChecksCanBeRepeated() {
        Fixture(advertised = 1).use { f ->
            val controller = f.controller()
            feedback(f, controller, "manual-before-auto", manual = true)
            assertEquals("up-to-date", controller.state())
            feedback(f, controller, "auto-after-manual", manual = false)
            assertEquals("idle", controller.state())
            assertTrue(f.events.none { it is NativeEvent.UpdateError ||
                it is NativeEvent.UpdateState && it.state == "up-to-date" })
            feedback(f, controller, "manual-again", manual = true)
            assertEquals("up-to-date", controller.state())
            assertEquals(0, f.host.installAttempts)
            assertTrue(f.requests.all { it.endsWith("manifest.json") })
        }
    }

    @Test fun manualFailureCannotLookLikeSuccessAndCanRecover() {
        Fixture(advertised = 1).use { f ->
            val controller = f.controller()
            f.manifestStatus = 503
            feedback(f, controller, "manual-error", manual = true)
            assertEquals("error", controller.state())
            assertTrue(f.events.filterIsInstance<NativeEvent.UpdateError>().single().message.contains("HTTP 503"))
            feedback(f, controller, "auto-error", manual = false)
            assertEquals("error", controller.state())
            assertTrue(f.events.none { it is NativeEvent.UpdateError })
            f.manifestStatus = 200
            feedback(f, controller, "manual-recovered", manual = true)
            assertEquals("up-to-date", controller.state())
            assertEquals(0, f.host.installAttempts)
        }
    }

    @Test fun repeatedManualChecksKeepVerifiedUpdatesReady() {
        Fixture().use { f ->
            f.controller().check()
            val store = UpdateStateStore(f.host.updateDirectory())
            val saved = requireNotNull(store.read())
            val bytes = store.apk(saved).readBytes()
            val controller = f.controller()
            for (id in listOf("ready-restored", "ready-rechecked", "ready-network-fallback")) {
                if (id == "ready-network-fallback") f.manifestStatus = 503
                feedback(f, controller, id, manual = true)
                assertEquals("ready", controller.state())
                assertEquals(saved.versionName, controller.version())
                assertArrayEquals(bytes, store.apk(requireNotNull(store.read())).readBytes())
                assertEquals(0, f.host.installAttempts)
            }
            assertEquals(1, f.requests.count { it.endsWith(".apk") })
        }
    }

    @Test fun manualRequestsJoinTheCurrentAutomaticCheck() = joinedCheck("joined-current", 1, 200, "up-to-date")

    @Test fun joinedManualRequestsReceiveTheAutomaticChecksFailure() = joinedCheck("joined-error", 1, 503, "error")

    @Test fun repeatedManualRequestsDoNotStartParallelDownloads() = joinedCheck("joined-ready", 2, 200, "ready")

    private fun joinedCheck(id: String, advertised: Int, status: Int, expected: String) {
        Fixture(advertised = advertised).use { f ->
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val completed = java.util.concurrent.CountDownLatch(1)
            val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            f.manifestStatus = status
            f.beforeManifest = {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            f.onEvent = { event ->
                if (event is NativeEvent.UpdateState && event.state in setOf("idle", "up-to-date", "ready", "error"))
                    completed.countDown()
            }
            val controller = f.controller(main = dispatcher, io = Dispatchers.IO)
            try {
                controller.onForeground()
                assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
                val bridge = com.mindtravel.reduction.platform.android.ui.bridge.UpdateBridge(controller)
                repeat(3) { bridge.check() }
                runBlocking(dispatcher) { } // A queue barrier observes all three manual entries before the response.
                val pending = JSONObject().put("state", controller.state()).put("requests", f.requests.size).put("manualRequests", 3)
                release.countDown()
                assertTrue(completed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                runBlocking(dispatcher) { } // Include the error event emitted after the terminal state.
                saveFeedback(f, controller, id, "idle", manual = true, requests = f.requests.toList(), joined = pending)
                assertEquals("checking", pending.getString("state"))
                assertEquals(1, pending.getInt("requests"))
                assertEquals(expected, controller.state())
                assertEquals(if (status == 200) 0 else 1, f.events.filterIsInstance<NativeEvent.UpdateError>().size)
                assertEquals(1, f.requests.count { it.endsWith("manifest.json") })
                assertEquals(if (advertised > 1 && status == 200) 1 else 0, f.requests.count { it.endsWith(".apk") })
                assertEquals(0, f.host.installAttempts)
            } finally {
                release.countDown()
                f.scope.cancel()
                dispatcher.close()
            }
        }
    }

    @Test fun withoutAPairedComputerChecksRestoreOrInstallNothingEvenWithAVerifiedCachedApk() {
        Fixture().use { f ->
            val enabled = f.controller()
            enabled.check()
            assertEquals("ready", enabled.state())
            val receipt = File(f.host.updateDirectory(), "ready.properties")
            val before = receipt.readBytes()
            f.requests.clear()
            f.events.clear()
            f.host.afterVerify = { error("An unpaired computer must not verify or restore cached updates") }
            f.available = false
            val disabled = f.controller()
            disabled.onForeground()
            disabled.check()
            disabled.install()
            disabled.onBackground()
            disabled.onForeground()
            assertEquals("idle", disabled.state())
            assertTrue(f.requests.isEmpty())
            assertTrue(f.events.isEmpty())
            assertEquals(0, f.assetChecks)
            assertEquals(0, f.host.installAttempts)
            assertArrayEquals(before, receipt.readBytes())

            feedback(f, disabled, "no-channel", manual = true)
            assertEquals("请先连接电脑",
                f.events.filterIsInstance<NativeEvent.UpdateError>().single().message)
            disabled.install()
            assertEquals("idle", disabled.state())
            assertTrue(f.requests.isEmpty())
            assertEquals(0, f.host.installAttempts)
            assertArrayEquals(before, receipt.readBytes())
        }
    }

    private fun feedback(f: Fixture, controller: UpdateController, id: String, manual: Boolean) {
        val before = controller.state()
        val offset = f.requests.size
        f.events.clear()
        if (manual) com.mindtravel.reduction.platform.android.ui.bridge.UpdateBridge(controller).check() else controller.check()
        saveFeedback(f, controller, id, before, manual, f.requests.drop(offset))
    }

    private fun saveFeedback(f: Fixture, controller: UpdateController, id: String, before: String,
                             manual: Boolean, requests: List<String>, joined: JSONObject? = null) {
        val events = f.events.map { event ->
            JSONObject().put("wire", event.wire).put("arguments", JSONArray(event.arguments.toList()))
        }
        feedbackCases += JSONObject().put("id", id).put("sequence", f.sequence).put("before", before).put("manual", manual)
            .put("state", controller.state()).put("version", controller.version())
            .put("events", JSONArray(events)).put("requests", JSONArray(requests))
            .put("installedCode", f.host.installed).put("channelCode", f.manifest.getInt("versionCode"))
            .put("installAttempts", f.host.installAttempts).putOpt("joined", joined)
    }

    companion object {
        private val feedbackCases = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()

        @JvmStatic @AfterClass fun saveManualFeedback() {
            val output = File(System.getenv("REDUCTION_UPDATE_EVIDENCE_DIR") ?: "build/reports/update-controller").apply { mkdirs() }
            File(output, "manual-feedback.json").writeText(JSONObject().put("schema", 1)
                .put("producer", "UpdateControllerTest")
                .put("testTask", System.getProperty("reduction.updateEvidenceTask", "unbound"))
                .put("cases", JSONArray(feedbackCases)).toString(2))
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun integer(value: Long) = ByteArray(8) { (value ushr (it * 8)).toByte() }
    private fun compressed(bytes: ByteArray) = ByteArrayOutputStream().apply {
        BZip2CompressorOutputStream(this).use { it.write(bytes) }
    }.toByteArray()
}
