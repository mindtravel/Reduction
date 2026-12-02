package com.mindtravel.reduction.plugin.skill.harness

import com.mindtravel.reduction.runtime.api.tasks.BlockReason
import com.mindtravel.reduction.runtime.api.tasks.ExecutorRequirements
import com.mindtravel.reduction.runtime.api.tasks.Route
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ExecutorRequirementsTest {
    @Test fun routeFor707RequiresSeparatelyConfiguredWslExecutor() {
        val plan = ExecutorRequirements.fromWire("wsl:android-device,wsl:adb", "emulator-5568")
        assertEquals("emulator-5568", plan.device?.serial)
        assertEquals("wsl:adb,wsl:android-device", plan.wire)
        assertEquals(BlockReason.EXECUTOR_ROUTE_UNAVAILABLE, plan.blockOnWindows?.reason)
        assertEquals(Route.Upstream, plan.blockOnWindows?.route)
        assertNull(ExecutorRequirements.fromWire("android-device,adb", "emulator-5568").blockOnWindows)
    }

    @Test fun aDeviceProbeHasExactlyOneValidTarget() {
        assertFailsWith<IllegalArgumentException> { ExecutorRequirements.fromWire("android-device", null) }
        assertFailsWith<IllegalArgumentException> { ExecutorRequirements.fromWire("android-device,wsl:android-device", "emulator-5568") }
        assertFailsWith<IllegalArgumentException> { ExecutorRequirements.fromWire("adb", "emulator-5568") }
        assertFailsWith<IllegalArgumentException> { ExecutorRequirements.fromWire("android-device", "-untrusted") }
        assertFailsWith<IllegalArgumentException> { ExecutorRequirements.fromWire("powershell", null) }
    }
}
