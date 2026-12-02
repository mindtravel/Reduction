package com.mindtravel.reduction.platform.android.hardware.pc

import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.platform.android.pc.HostPins
import com.mindtravel.reduction.platform.android.pc.PinnedHostKeyRepository
import com.mindtravel.reduction.platform.android.pc.SshPcClient

import android.content.SharedPreferences
import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.AccountSessionStore
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.platform.android.pc.ui.PcController
import com.mindtravel.reduction.platform.android.sync.AccountComputerGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer

class UnconfiguredPcStartupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun freshSettingsReachTheControllerThroughRealAccountAndSshGateways() {
        for (host in listOf("", " \t ")) {
            val settings = AppSettings(pcHost = host, pcPort = 22, pcUser = "")
            val directory = temporary.newFolder()
            var sshRequests = 0
            var keyRequests = 0
            var accountRequests = 0
            val ssh = SshPcClient(HostPins(directory), { _, _, _ ->
                sshRequests++
                error("An unconfigured startup must not connect SSH")
            }) { keyRequests++; error("A pin read must not generate an identity key") }
            val choices = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "contains" -> false
                    "getString" -> args[1]
                    else -> error("Unexpected preference operation: " + method.name)
                }
            } as SharedPreferences
            val account = AccountDeviceClient("android", object : AccountSessionStore {
                override fun load(): String? = null
                override fun save(value: String) { error("Startup must not write account credentials") }
                override fun clear() { error("Startup must not clear account credentials") }
            }, { _, _, _, _ -> accountRequests++; error("Startup must not contact an account service") }, { 0L })
            val gateway = AccountComputerGateway(choices, ssh, account)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val events = mutableListOf<NativeEvent>()
            val profile = PcProfile(settings.pcHost, settings.pcPort, settings.pcUser)
            try {
                val controller = PcController(object : SettingsGateway { override fun load() = settings }, gateway,
                    object : EventSink { override fun emit(event: NativeEvent) { events += event } }, scope,
                    { _, _ -> error("Startup must not probe a relay") }, "",
                    configuredProfile = { gateway.profile(profile) }, accountSelected = { gateway.selected },
                    clock = { 0L }, ioDispatcher = Dispatchers.Unconfined)
                try {
                    controller.connectSaved()
                    assertNull(ssh.pairedHostKey(profile))
                    assertNull(gateway.pairedHostKey(profile))
                    assertEquals("disconnected", controller.state())
                    assertFalse(controller.isConnected())
                    assertEquals(0L, controller.generation(profile))
                    val status = JSONObject(controller.statusJson())
                    assertEquals("disconnected", status.getString("state"))
                    assertFalse(status.getBoolean("sshConnected"))
                    assertTrue(status.isNull("checkedAt"))
                    assertEquals(0L, status.getLong("validForMs"))
                    assertEquals(0, sshRequests)
                    assertEquals(0, keyRequests)
                    assertEquals(0, accountRequests)
                    assertTrue(events.isEmpty())
                    assertFalse(File(directory, "hosts").exists())
                } finally { controller.close() }
            } finally { scope.cancel(); gateway.close() }
        }
    }

    private val key = ByteBuffer.allocate(51).putInt(11).put("ssh-ed25519".toByteArray())
        .putInt(32).put(ByteArray(32) { 7 }).array()
    private val fingerprint = PinnedHostKeyRepository.fingerprint(key)

    @Test fun actualConnectionsAndPinWritesStillRejectAnEmptyEndpoint() {
        val directory = temporary.newFolder()
        val pins = HostPins(directory)
        var requests = 0
        val client = SshPcClient(pins, { _, _, _ -> requests++; error("Invalid endpoint reached SSH") }) {
            error("Invalid endpoint generated a key")
        }
        val empty = PcProfile("", 22, "fixture")
        try {
            assertThrows(IllegalArgumentException::class.java) { client.connect(empty) }
            assertThrows(IllegalArgumentException::class.java) { pins.recordVerified(empty, null, fingerprint, key) }
            assertEquals(0, requests)
            assertFalse(File(directory, "hosts").exists())
        } finally { client.close() }
    }

    @Test fun configuredPinReadsPreserveHostScopeAndPropagateRealReadFailures() {
        val directory = temporary.newFolder()
        val pins = HostPins(directory)
        val profile = PcProfile("fixture.invalid", 22, "")
        pins.recordVerified(profile, null, fingerprint, key)
        val client = SshPcClient(pins, { _, _, _ -> error("Reading trust must not connect") }) {
            error("Reading trust must not create keys")
        }
        try {
            assertEquals(fingerprint, client.pairedHostKey(profile))
            assertNull(client.pairedHostKey(profile.copy(port = 2222)))
            assertThrows(IllegalArgumentException::class.java) { client.pairedHostKey(profile.copy(port = 0)) }
            assertThrows(IllegalArgumentException::class.java) { client.pairedHostKey(profile.copy(host = "bad host")) }
            val stored = requireNotNull(File(directory, "hosts").listFiles()).single()
            assertTrue(stored.delete())
            assertTrue(stored.mkdir())
            assertThrows(IOException::class.java) { client.pairedHostKey(profile) }
        } finally { client.close() }
    }
}
