package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.runtime.loading.plugin.HarnessPlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin
import com.mindtravel.reduction.runtime.platform.SideHarnessFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHostTest {
    @Test fun theHostDiscoversTheMainAndSideHarnesses() {
        val host = PluginHost.shared()
        assertEquals("superagent", host.require(PluginKind.HARNESS, "superagent").id)
        assertTrue(host.require(PluginKind.HARNESS, "superagent") is DesktopHarnessPlugin)
        assertEquals("superagent-beta", host.require(PluginKind.HARNESS, "superagent-beta").id)
        assertTrue(host.require(PluginKind.HARNESS, "superagent-beta") is DesktopHarnessPlugin)
        val side = host.all(HarnessPlugin::class.java).filterIsInstance<SideHarnessFactory>()
        assertTrue(side.any { it.id == "opencode" })
    }

    @Test fun theShippedDefaultIsBetaAndTheOldHarnessStaysInstalled() {
        // The shipped default is beta; the old harness is still selected explicitly by its id.
        val id = WORKSPACE_HARNESS
        assertEquals("superagent-beta", id)
        assertEquals(id, PluginHost.shared().require(PluginKind.HARNESS, id).id)
        assertEquals("superagent", PluginHost.shared().require(PluginKind.HARNESS, "superagent").id)
        assertTrue(PluginHost.shared().require(PluginKind.HARNESS, "superagent") is DesktopHarnessPlugin)
        assertTrue(PluginHost.shared().require(PluginKind.HARNESS, "superagent-beta") is DesktopHarnessPlugin)
        assertTrue(PluginHost.shared().require(PluginKind.HARNESS, "superagent-beta").let { it as DesktopHarnessPlugin }.ownsConversation)
        assertFalse(PluginHost.shared().require(PluginKind.HARNESS, "superagent").let { it as DesktopHarnessPlugin }.ownsConversation)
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
