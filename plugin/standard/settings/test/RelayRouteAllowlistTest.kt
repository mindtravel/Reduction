package com.mindtravel.reduction.plugin.standard.settings.account

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RelayRouteAllowlistTest {
    private val accepted = listOf("health", "join", "exchange", "parts", "control")
    private val session = JSONObject()
        .put("token", "synthetic-account-session-012345678901234")
        .put("expiresAt", 9_999_999_999_999)
        .put("owner", "owner").toString()

    private fun device(seen: MutableList<String>): AccountDeviceClient {
        val store = object : AccountSessionStore {
            override fun load(): String = session
            override fun save(value: String) = Unit
            override fun clear() = Unit
        }
        return AccountDeviceClient("android", store, { route, _, _, _ ->
            seen.add(route)
            AccountResponse(200, "{}")
        }) { 1_000L }
    }

    private fun cloud(seen: MutableList<String>): CloudPairingClient =
        CloudPairingClient { route, _, _, _ ->
            seen.add(route)
            AccountResponse(200, "{}")
        }

    @Test fun bothRelayClientsAcceptTheSharedRoutes() {
        val seen = mutableListOf<String>()
        val device = device(seen)
        val cloud = cloud(seen)
        for (route in accepted) {
            val packet = if (route == "health") null else JSONObject()
            device.relay(route, "owner", packet, null)
            cloud.relay(route, "token", packet, null)
        }
        assertEquals(accepted.flatMap { listOf("sync/$it", "sync/$it") }, seen)
    }

    @Test fun bothRelayClientsRefuseAnUnknownRoute() {
        val seen = mutableListOf<String>()
        assertThrows(IllegalArgumentException::class.java) {
            device(seen).relay("unknown", "owner", JSONObject(), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            cloud(seen).relay("unknown", "token", JSONObject(), null)
        }
        assertEquals(emptyList<String>(), seen)
    }
}
