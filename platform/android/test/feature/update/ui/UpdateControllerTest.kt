package com.mindtravel.reduction.feature.update.ui

import com.mindtravel.reduction.core.events.EventSink
import com.mindtravel.reduction.core.events.NativeEvent
import com.mindtravel.reduction.core.host.UpdateHost
import com.mindtravel.reduction.hardware.update.UpdateClient
import com.mindtravel.reduction.hardware.update.UpdateInstaller
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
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

    internal inner class Fixture(patch: ByteArray? = null, advertised: Int = 2) : AutoCloseable {
        val folder = temporary.newFolder()
        val host = Host(folder)
        val bytes = ByteArray(120_000) { 34 }
        val requests = mutableListOf<String>()
        val events = mutableListOf<NativeEvent>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var assetChecks = 0
        val manifest = JSONObject().put("versionName", "9.0.2").put("versionCode", advertised)
            .put("apk", "Reduction-v9.0.2.apk").put("sha256", digest(bytes)).apply {
                if (patch != null) put("patch", JSONObject().put("fromVersionCode", 1)
                    .put("apk", "patch-1-2.bin").put("sha256", digest(patch)))
            }
        val client = UpdateClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.encodedPath
            val body = when {
                request.url.encodedPath.endsWith("manifest.json") -> manifest.toString().toByteArray()
                request.url.encodedPath.endsWith("patch-1-2.bin") -> checkNotNull(patch)
                request.url.encodedPath.endsWith("Reduction-v9.0.2.apk") -> bytes
                else -> error("Unexpected update request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(body.toResponseBody()).build()
        }.build())
        fun controller(manifestUrl: String = "https://updates.fixture.invalid/Reduction/manifest.json") =
            UpdateController(host, client, { _, _ -> assetChecks++; false },
            object : EventSink { override fun emit(event: NativeEvent) { events += event } },
            scope, Dispatchers.Unconfined, Dispatchers.Unconfined, manifestUrl = manifestUrl)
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
            File(output, "controller.json").writeText(JSONObject().put("status", "passed")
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
            val before = com.mindtravel.reduction.core.Logs.since(0).second
            val controller = f.controller(); controller.check()
            assertTrue(com.mindtravel.reduction.core.Logs.since(before).first.any { it.contains("Update patch rejected: 补丁结果校验失败") })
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

    @Test fun disabledChannelNeverChecksRestoresOrInstallsEvenWithAVerifiedCachedApk() {
        Fixture().use { f ->
            val enabled = f.controller()
            enabled.check()
            assertEquals("ready", enabled.state())
            val receipt = File(f.host.updateDirectory(), "ready.properties")
            val before = receipt.readBytes()
            f.requests.clear()
            f.events.clear()
            f.host.afterVerify = { error("A disabled channel must not verify or restore cached updates") }
            val disabled = f.controller(manifestUrl = "")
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

            disabled.check(userInitiated = true)
            assertEquals("当前版本未配置更新地址，无法检查更新",
                f.events.filterIsInstance<NativeEvent.UpdateError>().single().message)
            disabled.install()
            assertEquals("idle", disabled.state())
            assertTrue(f.requests.isEmpty())
            assertEquals(0, f.host.installAttempts)
            assertArrayEquals(before, receipt.readBytes())
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun integer(value: Long) = ByteArray(8) { (value ushr (it * 8)).toByte() }
    private fun compressed(bytes: ByteArray) = ByteArrayOutputStream().apply {
        BZip2CompressorOutputStream(this).use { it.write(bytes) }
    }.toByteArray()
}
