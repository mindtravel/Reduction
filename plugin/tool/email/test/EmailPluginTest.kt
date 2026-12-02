package com.mindtravel.reduction.plugin.tool.email

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailPluginTest {
    @Test
    fun emailIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "email")
        assertNotNull(plugin)
        assertTrue(plugin is EmailPlugin)
    }

    @Test
    fun itsKindIsTool() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "email")
        assertEquals(PluginKind.TOOL, plugin!!.kind)
    }

    @Test
    fun itContributesNoToolsYet() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "email") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertTrue(tools.isEmpty())
    }
}
