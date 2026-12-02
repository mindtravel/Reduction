package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePluginTest {
    @Test
    fun workspaceIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "workspace")
        assertNotNull(plugin)
        assertTrue(plugin is WorkspacePlugin)
    }

    @Test
    fun workspaceReportsItsKindAndId() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "workspace") as ToolPlugin
        assertEquals(PluginKind.TOOL, plugin.kind)
        assertEquals("workspace", plugin.id)
    }

    @Test
    fun itContributesNoToolsUntilContextCanBeProvided() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "workspace") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertEquals(emptyList<String>(), tools.map { it.spec.name })
    }
}
