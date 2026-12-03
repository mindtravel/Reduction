package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.loading.plugin.HarnessPlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.platform.SideHarnessFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHostTest {
    @Test fun theHostDiscoversTheMainAndSideHarnesses() {
        val host = PluginHost.of(PluginHost::class.java.classLoader)
        assertEquals("superagent", host.require(PluginKind.HARNESS, "superagent").id)
        assertTrue(host.require(PluginKind.HARNESS, "superagent") is SuperAgentHarnessPluginContract)
        val side = host.all(HarnessPlugin::class.java).filterIsInstance<SideHarnessFactory>()
        assertTrue(side.any { it.id == "opencode" })
    }

    @Test fun theHostServesTheExistingCatalogueShape() {
        val catalog = PluginHost.of(PluginHost::class.java.classLoader).catalog("tool")
        assertTrue(catalog!!.contains("\"mika-phone\""))
        assertTrue(catalog.contains("\"mika_phone_task\""))
    }
}
