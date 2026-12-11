package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class PcConnectionGatewayTest {
    private val library = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
    private val directProfile = PcProfile("pc.example.test", 22, "owner")
    private val key = ByteArray(32) { 1 }
    private val identity = RelayIdentity(library, "phone", "credential-hex", key)

    private class Direct : TestPcGateway() {
        var connected = true
        var pinned: String? = "ssh-pin"
        var requests = 0
        override fun isConnected() = connected
        override fun isConnectedTo(profile: PcProfile) = connected
        override fun pairedHostKey(profile: PcProfile): String? = pinned
        override fun connect(profile: PcProfile) { connected = true }
        override fun info(profile: PcProfile) = PcInfo(hostname = "direct")
        override fun exec(profile: PcProfile, command: String) = "direct"
        override fun send(profile: PcProfile, command: String, input: ByteArray) = "direct"
        override fun publicKey() = "fixture-phone-key"
        override fun close() { connected = false }
        override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                   cancellation: CancelSignal?): PcCommandResult {
            requests++
            return PcCommandResult(0, """{"protocol":"personal-v1","library":"2bc35c29-e3c1-4356-816f-f350c9cf6729"}""", "")
        }
        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                      cancellation: CancelSignal?): String =
            executePinned(profile, hostKey, command, input, cancellation).stdout
    }

    private class Directory(var value: RelayChoice? = null) : RelayDirectory {
        var cleared = 0
        override fun load() = value
        override fun save(choice: RelayChoice) { value = choice }
        override fun clear() { value = null; cleared++ }
    }

    private class Keys(var value: RelayIdentity? = null) : RelayIdentitySource {
        override fun current() = value
        override fun clear() { value = null }
    }

    private class Transport(var syncStatus: Int = 200) : RelayTransport {
        val syncs = mutableListOf<String>()
        var infoCalls = 0
        override fun info(base: String, cancellation: CancelSignal?): RelayResponse {
            infoCalls++
            return RelayResponse(200, JSONObject().put("library", "2bc35c29-e3c1-4356-816f-f350c9cf6729").put("online", true).toString())
        }
        override fun redeem(base: String, join: JSONObject, cancellation: CancelSignal?) = RelayResponse(200, "{}")
        override fun sync(base: String, route: String, credential: String, payload: JSONObject?, cancellation: CancelSignal?): RelayResponse {
            syncs += route
            return if (syncStatus == 200)
                RelayResponse(200, JSONObject().put("protocol", "personal-v1").put("library", "relay").toString())
            else RelayResponse(syncStatus, """{"error":"not_paired"}""")
        }
        override fun manifest(base: String, credential: String, cancellation: CancelSignal?) = RelayResponse(404)
        override fun file(base: String, credential: String, name: String, offset: Long, destination: File,
                          append: Boolean, cancellation: CancelSignal?) = RelayResponse(404)
    }

    private fun gateway(direct: Direct = Direct(), transport: Transport = Transport(),
                        directory: Directory = Directory(RelayChoice(library, "https://relay.test/api")),
                        keys: Keys = Keys(identity)): PcConnectionGateway =
        PcConnectionGateway(direct, keys, directory, transport)

    @Test fun directConnectionNeverSendsABusinessRequestToTheRelay() {
        val direct = Direct()
        val transport = Transport()
        val subject = gateway(direct, transport)
        assertEquals(directProfile, subject.profile(directProfile))
        assertEquals("ssh-pin", subject.pairedHostKey(directProfile))
        val health = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.HEALTH)
        val reply = subject.sendToPinnedHost(directProfile, "ssh-pin", health, byteArrayOf(), null)
        assertTrue(reply.contains(library))
        assertEquals(1, direct.requests)
        assertTrue(transport.syncs.isEmpty())
    }

    @Test fun whenDirectIsUnavailableTheSameRequestGoesThroughTheRelay() {
        val direct = Direct().apply { connected = false }
        val transport = Transport()
        val subject = gateway(direct, transport)
        assertEquals("ssh-pin", subject.pairedHostKey(directProfile))
        assertTrue(subject.isConnectedTo(directProfile))
        val health = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.HEALTH)
        val reply = subject.sendToPinnedHost(directProfile, "ssh-pin", health, byteArrayOf(), null)
        assertTrue(reply.contains("personal-v1"))
        assertEquals(listOf("health"), transport.syncs)
        assertEquals(0, direct.requests)
    }

    @Test fun aRelayOnlyPairingUsesTheRelayProfileAndStaysUsableWithNoExpiry() {
        val direct = Direct().apply { connected = false; pinned = null }
        val transport = Transport()
        var now = 1_000L
        val keys = Keys(identity)
        val subject = gateway(direct, transport, keys = keys)
        assertEquals(PcProfile.RELAY, subject.profile(PcProfile("", 22, "")))
        assertTrue(subject.relaySelected())
        // No token or clock is involved: thirty-one days later the same credential still authorizes.
        now += 31L * 24 * 60 * 60 * 1000
        val health = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.HEALTH)
        subject.sendToPinnedHost(PcProfile.RELAY, library, health, byteArrayOf(), null)
        assertEquals(listOf("health"), transport.syncs)
        assertEquals(identity.credential, keys.current()!!.credential)
    }

    @Test fun revocationClearsTheLocalSelectionAndReturnsToScanning() {
        val direct = Direct().apply { connected = false; pinned = null }
        val directory = Directory(RelayChoice(library, "https://relay.test/api"))
        val keys = Keys(identity)
        val transport = Transport(syncStatus = 401)
        val subject = PcConnectionGateway(direct, keys, directory, transport)
        val health = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.HEALTH)
        val failure = assertThrows(RelayNotPaired::class.java) {
            subject.sendToPinnedHost(PcProfile.RELAY, library, health, byteArrayOf(), null)
        }
        assertEquals("电脑配对已失效，请重新扫码", failure.message)
        assertEquals(1, directory.cleared)
        assertNull(directory.value)
        assertFalse(subject.isConnectedTo(PcProfile.RELAY))
        assertEquals(PcProfile("", 22, ""), subject.profile(PcProfile("", 22, "")))
    }

    @Test fun pairingReadsTheDesktopLibraryBeforeRedeeming() {
        val transport = Transport()
        val subject = gateway(transport = transport)
        assertEquals(library, subject.library("https://relay.test/api", null))
        assertEquals(1, transport.infoCalls)
    }
}
