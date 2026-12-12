package com.mindtravel.reduction.checks.application.core.account

import com.mindtravel.reduction.plugin.standard.settings.account.AccountAction
import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.AccountResponse
import com.mindtravel.reduction.plugin.standard.settings.account.AccountSessionStore
import com.mindtravel.reduction.plugin.standard.settings.account.EncryptedAccountSession
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files
import javax.crypto.KeyGenerator

class AccountDeviceClientTest {
    @Test
    fun approvalWaitsForServiceAndRestoresADeviceSession() {
        val fixture = Fixture()
        val client = fixture.client()
        assertEquals("signed-out", client.perform("status").status)
        val begun = client.perform("start")
        assertEquals("pending", begun.status)
        assertEquals("https://ai.7-sunday.com/Reduction/account/device#ABCD-1234", begun.browserUrl.toString())
        assertFalse(begun.presentation.toString().contains(DEVICE))
        assertNull(fixture.store.value)
        assertEquals("pending", client.perform("poll").status)
        assertEquals(0, fixture.polls)
        fixture.clock += 3_000
        assertEquals("pending", client.perform("poll").status)
        fixture.clock += 3_000
        fixture.restrictPoll = true
        assertEquals(9_000, client.perform("poll").presentation.getInt("pollAfterMs"))
        fixture.approved = true
        fixture.restrictPoll = false
        fixture.clock += 9_000
        val signedIn = client.perform("poll")
        assertEquals("signed-in", signedIn.status)
        assertFalse(signedIn.presentation.toString().contains(TOKEN))
        assertNotNull(fixture.store.value)

        val reopened = fixture.client("desktop")
        assertEquals("sample@example.invalid", reopened.perform("status").presentation.getString("username"))
        assertEquals(1, fixture.validations)
        assertEquals("signed-out", reopened.perform("logout").status)
        assertNull(fixture.store.value)
        assertEquals(1, fixture.revocations)
        assertEquals("pending", reopened.perform("start").status)
    }

    @Test
    fun wrongBrowserOriginAndExpiredAttemptsCannotCreateSessions() {
        val fixture = Fixture()
        val client = fixture.client()
        fixture.approvalUrl = "https://different.invalid/Reduction/account/device#ABCD-1234"
        val wrong = client.perform("start")
        assertEquals("unavailable", wrong.status)
        assertNull(wrong.browserUrl)
        fixture.approvalUrl = "https://ai.7-sunday.com/Reduction/account/device#ABCD-1234"
        assertEquals("pending", client.perform("start").status)
        fixture.clock += 301_000
        assertEquals("signed-out", client.perform("poll").status)
        assertEquals(0, fixture.polls)
        assertNull(fixture.store.value)
    }

    @Test
    fun logoutClearsLocalPersistenceWhenServerRevocationIsUnconfirmed() {
        val fixture = Fixture()
        val first = fixture.client()
        first.perform("start")
        fixture.approved = true
        fixture.clock += 3_000
        assertEquals("signed-in", first.perform("poll").status)
        fixture.failLogout = true
        val logout = first.perform("logout")
        assertEquals("signed-out", logout.status)
        assertEquals("revocation-unconfirmed", logout.presentation.getString("message"))
        assertEquals("signed-out", fixture.client().perform("status").status)
    }

    @Test
    fun relayRequiresTheBoundOwnerAndUsesANewBearerForTheSameOwner() {
        val fixture = Fixture()
        val client = fixture.client()
        assertThrows(IllegalStateException::class.java) { client.relay("health", "sample", null, null) }
        client.perform("start")
        fixture.approved = true
        fixture.clock += 3_000
        assertEquals("signed-in", client.perform("poll").status)
        assertEquals("sample", client.sessionOwner())
        assertThrows(IllegalStateException::class.java) { client.relay("health", "another", null, null) }
        assertEquals(0, fixture.relays)
        assertEquals("personal-library-v3", client.relay("health", "sample", null, null).getString("protocol"))
        fixture.denyRelay = true
        assertThrows(IllegalStateException::class.java) { client.relay("health", "sample", null, null) }
        assertEquals("sample", client.sessionOwner())
        assertEquals(2, fixture.relays)
        client.perform("logout")
        fixture.activeToken = TOKEN + "-renewed"
        fixture.denyRelay = false
        client.perform("start")
        fixture.clock += 3_000
        assertEquals("signed-in", client.perform("poll").status)
        assertEquals("sample", client.sessionOwner())
        client.relay("health", "sample", null, null)
        assertEquals(fixture.activeToken, fixture.relayToken)
    }

    @Test
    fun nativeStorageWritesCiphertextAndClearsItWithoutAccessingTheLibrary() {
        val area = Files.createTempDirectory("account-store-test")
        val file = area.resolve("account-session")
        val cipher = SettingsCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        val store = EncryptedAccountSession(file) { cipher }
        try {
            store.save(TOKEN)
            assertFalse(String(Files.readAllBytes(file), Charsets.UTF_8).contains(TOKEN))
            assertEquals(TOKEN, EncryptedAccountSession(file) { cipher }.load())
            Files.write(file, "invalid".toByteArray())
            assertThrows(Exception::class.java) { store.load() }
            store.clear()
            assertNull(store.load())
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(area)
        }
    }

    private val AccountAction.status get() = presentation.getString("status")

    private class MemoryStore : AccountSessionStore {
        var value: String? = null
        override fun load(): String? = value
        override fun save(value: String) { this.value = value }
        override fun clear() { value = null }
    }

    private class Fixture {
        val store = MemoryStore()
        var clock = 100_000L
        var polls = 0
        var validations = 0
        var revocations = 0
        var approved = false
        var restrictPoll = false
        var failLogout = false
        var activeToken = TOKEN
        var denyRelay = false
        var relays = 0
        var relayToken: String? = null
        var approvalUrl = "https://ai.7-sunday.com/Reduction/account/device#ABCD-1234"

        fun client(platform: String = "android") = AccountDeviceClient(platform, store, ::answer) { clock }

        private fun answer(path: String, payload: JSONObject?, token: String?, signal: CancelSignal?): AccountResponse = when (path) {
            "device/start" -> {
                require(payload?.optString("client") in setOf("android", "desktop"))
                AccountResponse(200, JSONObject().put("device_code", DEVICE).put("user_code", "ABCD-1234")
                    .put("verification_uri_complete", approvalUrl).put("expires_in", 300).put("interval", 3).toString())
            }
            "device/token" -> {
                assertEquals(DEVICE, payload?.getString("device_code"))
                polls++
                when {
                    restrictPoll -> AccountResponse(429, retryAfterSeconds = 9)
                    !approved -> AccountResponse(202, """{"error":"authorization_pending"}""")
                    else -> AccountResponse(200, account().put("access_token", activeToken).put("token_type", "Bearer")
                        .put("expires_in", 2_592_000).toString())
                }
            }
            "session" -> {
                assertEquals(activeToken, token)
                validations++
                AccountResponse(200, account().toString())
            }
            "logout" -> {
                assertEquals(activeToken, token)
                revocations++
                AccountResponse(if (failLogout) 503 else 204)
            }
            "sync/health" -> {
                signal?.ensureActive()
                assertEquals(activeToken, token)
                assertNull(payload)
                relays++
                relayToken = token
                if (denyRelay) AccountResponse(403, """{"error":"desktop_not_linked"}""")
                else AccountResponse(200, """{"protocol":"personal-library-v3","library":"fixture"}""")
            }
            else -> error("Unexpected account route")
        }

        private fun account() = JSONObject().put("account", JSONObject().put("id", "sample")
            .put("username", "sample@example.invalid"))
    }

    companion object {
        private const val DEVICE = "synthetic-device-proof-012345678901234"
        private const val TOKEN = "synthetic-account-session-012345678901234"
    }
}
