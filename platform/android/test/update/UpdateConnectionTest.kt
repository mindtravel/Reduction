package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.sync.PhoneBackendEndpoint
import com.mindtravel.reduction.platform.android.sync.PhoneBackendSelection
import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.host.UpdateHost
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.pc.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class UpdateConnectionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun pairing(folder: File): SealedPersonalExchange.Pairing {
        val phoneId = BlobHash.of("connection-phone".toByteArray()).value
        val desktop = PersonalStore(JdbcLedger(File(folder, "desktop.db")))
        val desktopExchange = SealedPersonalExchange(desktop)
        val reply = desktopExchange.pairDirect(JSONObject().put("phone", phoneId).put("library", desktop.libraryId.value))
        return SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "phone.db"))))
            .saveDirectPairing(reply, desktop.libraryId, phoneId) { true }
    }

    private fun signedManifest(pair: SealedPersonalExchange.Pairing): String {
        val sha = "b".repeat(64)
        val body = JSONObject().put("versionName", "1.0.191").put("versionCode", 249)
            .put("apk", "Reduction-v1.0.191.apk").put("sha256", sha)
            .put("files", JSONArray().put(JSONObject().put("name", "Reduction-v1.0.191.apk").put("size", 100_000).put("sha256", sha)))
        body.put("signature", pair.signManifest(body))
        return body.toString()
    }

    @Test fun sharedWindowsEndpointAndRestrictedRelay() {
        val pair = pairing(tmp.newFolder())
        val commands = mutableListOf<String>()
        var profile = PcProfile("host", 22, "user")
        var generation = 1L
        var library: String? = "paired"
        var change: () -> Unit = {}
        var failure = false
        val gateway = object : TestPcGateway() {
            override fun isConnected() = true
            override fun pairedHostKey(profile: PcProfile) = "key"
            override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray, cancellation: CancelSignal?): String {
                commands += command
                check(command.endsWith("/personal/health"))
                return if (command.startsWith("curl.exe ")) JSONObject().put("protocol", PersonalWire.PROTOCOL).put("library", library ?: "first").toString() else ""
            }
            override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray, cancellation: CancelSignal?): PcCommandResult {
                commands += command
                check(command.endsWith("/update/manifest"))
                change()
                if (failure) return PcCommandResult(1, "", "")
                return PcCommandResult(0, signedManifest(pair) + "\n200", "")
            }
        }
        val endpoints = PhoneBackendSelection(gateway) { _, _ ->
            PhoneBackendSelection.Binding(generation, library, library?.let { "peer" }, "local")
        }
        val source = PairedUpdateSource(gateway, endpoints, { profile }, { pair })
        endpoints.select(profile, "key")
        val report = JSONObject().put("version", source.fetch()!!.versionCode)
            .put("direct", JSONArray(commands.map { it.substringBefore(' ') }))
        check(commands.size == 3 && commands.last().startsWith("curl.exe "))
        change = { generation++ }
        val rejected = runCatching { source.fetch() }.exceptionOrNull() is UpdateUnavailable
        check(rejected)
        report.put("rejected", rejected)
        change = { library = "other" }
        check(runCatching { source.fetch() }.exceptionOrNull() is UpdateUnavailable)
        change = {}
        commands.clear()
        source.fetch()
        check(commands.size == 3)
        library = null
        commands.clear()
        check(source.fetch()?.versionCode == 249 && commands.size == 3)
        profile = profile.copy(user = "reduction-sync")
        commands.clear()
        report.put("relay", source.fetch()!!.versionCode)
        check(commands.single() == PhoneBackendEndpoint.configured.updateManifestCommand())
        val events = mutableListOf<NativeEvent>()
        val host = object : UpdateHost {
            override fun updateDirectory() = tmp.root
            override fun installedVersionCode() = 248L
            override fun installedApk(): File = error("unused")
            override fun installApk(file: File): Unit = error("unused")
            override fun verifyUpdateApk(file: File, versionCode: Int): Unit = error("unused")
            override suspend fun updateInstallBlockReason(): String? = null
        }
        failure = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = UpdateController(host, source, { false }, TestEventSink(events), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
            controller.check(true)
            val message = events.filterIsInstance<NativeEvent.UpdateError>().single().message
            check("中继" in message)
            report.put("manual", message)
            val count = commands.size
            controller.onComputerVerified()
            check(commands.size == count)
        } finally { scope.cancel() }
        File("build/reports/update-connection.json").apply { requireNotNull(parentFile).mkdirs(); writeText(report.toString()) }
    }
}
