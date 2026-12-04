package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RelaySettingsTest {
    @Test
    fun `defaults match the old PowerShell supervisor timings`() {
        val settings = RelaySettings.fromJson(JSONObject())
        assertEquals(1_000L, settings.pollMillis)
        assertEquals(1_000L, settings.restartBackoffMillis)
        assertEquals(75_000L, settings.stopTimeoutMillis)
        assertEquals(68_000L, settings.drainTimeoutMillis)
        assertEquals(100L, settings.signalPollMillis)
        assertEquals(5_000L, settings.sourceAddressRefreshMillis)
    }

    @Test
    fun `known public-sync keys are accepted and timing keys override defaults`() {
        val settings = RelaySettings.fromJson(
            JSONObject()
                .put("Host", "example.invalid")
                .put("Port", 22)
                .put("LocalPort", 18_781)
                .put("BackendPort", 8_780)
                .put("InterfaceAlias", "Ethernet")
                .put("IdentityFile", "id")
                .put("TokenFile", "token")
                .put("KnownHostsFile", "known_hosts")
                .put("pollMillis", 5)
                .put("restartBackoffMillis", 7)
                .put("stopTimeoutMillis", 9)
                .put("drainTimeoutMillis", 11)
                .put("signalPollMillis", 13)
                .put("sourceAddressRefreshMillis", 17),
        )
        assertEquals(5L, settings.pollMillis)
        assertEquals(7L, settings.restartBackoffMillis)
        assertEquals(9L, settings.stopTimeoutMillis)
        assertEquals(11L, settings.drainTimeoutMillis)
        assertEquals(13L, settings.signalPollMillis)
        assertEquals(17L, settings.sourceAddressRefreshMillis)
    }

    @Test
    fun `unknown keys and invalid values fail clearly`() {
        assertThrows(IllegalArgumentException::class.java) {
            RelaySettings.fromJson(JSONObject().put("unknownSetting", 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelaySettings.fromJson(JSONObject().put("pollMillis", "soon"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelaySettings.fromJson(JSONObject().put("pollMillis", 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelaySettings.fromJson(JSONObject().put("restartBackoffMillis", -1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelaySettings.fromJson(JSONObject().put("stopTimeoutMillis", 1.5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelaySettings.fromJson(JSONObject().put("sourceAddressRefreshMillis", 0))
        }
    }
}
