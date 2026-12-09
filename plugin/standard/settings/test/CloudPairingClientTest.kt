package com.mindtravel.reduction.plugin.standard.settings.account

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudPairingClientTest {
    private val token = "A".repeat(43)
    private val library = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
    private val packet = JSONObject().put("protocol", "personal-invitation-v1").put("nonce", "A".repeat(16)).put("body", "A".repeat(24))
    private val sealed = JSONObject(packet.toString()).put("body", "B".repeat(24))

    @Test fun libraryReadsOnlyTheConfiguredDesktopIdentity() {
        var seenToken: String? = "not-requested"
        val client = CloudPairingClient { route, payload, bearer, _ ->
            assertEquals("pair/info", route)
            assertEquals(null, payload)
            seenToken = bearer
            AccountResponse(200, JSONObject().put("library", library).toString())
        }
        assertEquals(library, client.library())
        assertEquals(null, seenToken)
    }

    @Test fun redeemSendsOnlyTheSealedJoinPacketAndReturnsTheDesktopReply() {
        var seenToken: String? = "not-requested"
        val client = CloudPairingClient { route, payload, bearer, _ ->
            assertEquals("pair/redeem", route)
            assertEquals(packet.toString(), payload?.getJSONObject("packet").toString())
            seenToken = bearer
            AccountResponse(200, JSONObject().put("token", token).put("token_type", "Bearer")
                .put("expires_in", 3600).put("library", library).put("reply", sealed).toString())
        }
        val grant = client.redeem(packet)
        assertEquals(token, grant.token)
        assertEquals(library, grant.library)
        assertEquals(3600, grant.expiresIn)
        assertEquals(sealed.toString(), grant.reply.toString())
        assertEquals(null, seenToken)
    }

    @Test fun relaySendsTheBearerWithoutAnAccountOwner() {
        val client = CloudPairingClient { route, payload, bearer, _ ->
            assertEquals("sync/join", route)
            assertEquals(token, bearer)
            assertEquals("packet", payload?.getString("protocol"))
            AccountResponse(200, JSONObject().put("protocol", "personal-invitation-v1").toString())
        }
        assertEquals("personal-invitation-v1",
            client.relay("join", token, JSONObject().put("protocol", "packet")).getString("protocol"))
        assertThrows(IllegalArgumentException::class.java) { client.relay("pair", token, null) }
    }

    @Test fun relayReportsAnExpiredGrant() {
        val client = CloudPairingClient { _, _, _, _ -> AccountResponse(401, "{}") }
        assertThrows(IllegalStateException::class.java) {
            client.relay("health", token, null)
        }
    }
}
