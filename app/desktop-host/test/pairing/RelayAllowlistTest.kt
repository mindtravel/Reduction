package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RelayAllowlistTest {
    @get:Rule val temporary = TemporaryFolder()
    private val store by lazy { PersonalStore(JdbcLedger(File(temporary.root, "pc.db"))) }

    @Test fun aFailedAllowStaysVisibleUntilARetrySucceeds() {
        val calls = mutableListOf<String>()
        var fail = 2
        val allowlist = RelayAllowlist(
            store,
            endpoint = { "http://relay.test/api" },
            token = { "tunnel-token" },
            sleep = {},
            send = { url, body, token ->
                calls += "$url|$token|$body"
                if (fail-- > 0) 503 else 204
            },
        )
        allowlist.allow("phone-hash", "digest")
        assertEquals(3, calls.size)
        assertTrue(calls.all { it.startsWith("http://relay.test/api/relay/allow|tunnel-token|") })
        assertTrue(allowlist.status().isNull("pending"))
        assertTrue(allowlist.status().isNull("error"))
    }

    @Test fun anExhaustedAllowIsReportedAndRetriedOnTheNextCall() {
        var fail = true
        val allowlist = RelayAllowlist(
            store,
            endpoint = { "http://relay.test/api" },
            token = { null },
            attempts = 2,
            sleep = {},
            send = { _, _, _ -> if (fail) 500 else 204 },
        )
        allowlist.allow("phone-hash", "digest")
        val status = allowlist.status()
        assertEquals("http_500", status.getString("error"))
        assertFalse(status.isNull("pending"))
        fail = false
        allowlist.allow("phone-hash", "digest")
        assertTrue(allowlist.status().isNull("error"))
        assertTrue(allowlist.status().isNull("pending"))
    }

    @Test fun removalSendsRevokeForTheRecordedPhone() {
        val calls = mutableListOf<String>()
        val allowlist = RelayAllowlist(
            store,
            endpoint = { "http://relay.test/api" },
            token = { null },
            sleep = {},
            send = { url, body, _ -> calls += "$url|$body"; 204 },
        )
        allowlist.revoke("phone-hash")
        assertEquals(listOf("""http://relay.test/api/relay/revoke|{"phone":"phone-hash"}"""), calls)
    }

    @Test fun noEndpointIsVisibleInsteadOfSilentlyDropped() {
        val allowlist = RelayAllowlist(store, endpoint = { null }, token = { null }, sleep = {},
            send = { _, _, _ -> error("must not send") })
        allowlist.allow("phone-hash", "digest")
        assertEquals("relay_endpoint_unconfigured", allowlist.status().getString("error"))
        assertFalse(allowlist.status().isNull("pending"))
    }
}
