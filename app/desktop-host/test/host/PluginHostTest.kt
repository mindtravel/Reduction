package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHostTest {
    @Test fun theHostDiscoversTheOneMainHarness() {
        val host = PluginHost.shared()
        assertEquals("superagent-beta", host.require(PluginKind.HARNESS, "superagent-beta").id)
        assertTrue(host.require(PluginKind.HARNESS, "superagent-beta") is DesktopHarnessPlugin)
    }

    @Test fun theShippedDefaultIsTheOnlyInstalledHarness() {
        val id = WORKSPACE_HARNESS
        assertEquals("superagent-beta", id)
        assertEquals(id, PluginHost.shared().require(PluginKind.HARNESS, id).id)
    }

    @Test fun theHostDiscoversEveryStandardComponent() {
        val ids = PluginHost.shared().all(StandardPlugin::class.java).map { it.id }.toSet()
        assertEquals(setOf("chat", "cards", "settings", "tasks", "voice"), ids)
    }

    @Test fun theHostServesTheExistingCatalogueShape() {
        val catalog = PluginHost.shared().catalog("tool")
        assertTrue(catalog!!.contains("\"mika-phone\""))
        assertTrue(catalog.contains("\"mika_phone_task\""))
    }
}
