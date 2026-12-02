package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.PhoneBackendEndpoint
import com.mindtravel.reduction.platform.android.sync.PhoneBackendRoute
import com.mindtravel.reduction.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneBackendEndpointTest {
    @Test fun relayRetainsBothConfiguredLoopbackPortsAndOnlyRelayRoutes() {
        val ports = setOf(BuildConfig.PHONE_BACKEND_PORT, BuildConfig.RELAY_ALTERNATE_PORT)
        val routes = mapOf("personal/health" to "health", "personal/join" to "join",
            "personal/exchange" to "exchange", "personal/parts" to "parts", "control/exchange" to "control")
        for (port in ports) {
            val base = "http://${BuildConfig.PHONE_BACKEND_HOST}:$port/"
            for ((path, action) in routes) assertEquals(action, PhoneBackendEndpoint.relayAction(base + path))
            assertNull(PhoneBackendEndpoint.relayAction(base + "personal/pair"))
            assertNull(PhoneBackendEndpoint.relayAction(base + "control/exchange?next=/personal/join"))
            assertNull(PhoneBackendEndpoint.relayAction("http://other.invalid:$port/control/exchange"))
        }
        val otherPort = (1024..65535).first { it !in ports }
        assertNull(PhoneBackendEndpoint.relayAction("http://${BuildConfig.PHONE_BACKEND_HOST}:$otherPort/control/exchange"))
    }

    @Test fun commandsUseTheConfiguredProgramForEachRemoteSystem() {
        for ((windows, program) in listOf(false to BuildConfig.REMOTE_POSIX_CURL, true to BuildConfig.REMOTE_WINDOWS_CURL)) {
            val command = PhoneBackendEndpoint(15397, windows).command(PhoneBackendRoute.CONTROL)
            assertEquals(program, command.substringBefore(' '))
            assertEquals("http://${BuildConfig.PHONE_BACKEND_HOST}:15397/control/exchange", command.substringAfterLast(' '))
        }
    }
}
