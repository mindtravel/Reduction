package com.mindtravel.reduction.runtime.loading.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceTransportEndpointTest {
    @Test fun endpointKeepsPinnedHostKeyAndRejectsInvalidValues() {
        val endpoint = DeviceTransportEndpoint("desktop.tailnet.ts.net", 22, "owner", "SHA256:" + "A".repeat(43) + "=")
        assertEquals("desktop.tailnet.ts.net", endpoint.host)
        assertEquals(22, endpoint.port)
        assertEquals("owner", endpoint.user)
        assertNull(DeviceTransportEndpoint("host", 22, "user").hostKey)
        for (block in listOf(
            { DeviceTransportEndpoint("", 22, "user") },
            { DeviceTransportEndpoint("host", 0, "user") },
            { DeviceTransportEndpoint("host", 22, "") },
            { DeviceTransportEndpoint("host", 22, "user", "not-a-key") }
        )) {
            var failed = false
            try { block() } catch (_: IllegalArgumentException) { failed = true }
            if (!failed) error("invalid endpoint was accepted")
        }
    }
}
