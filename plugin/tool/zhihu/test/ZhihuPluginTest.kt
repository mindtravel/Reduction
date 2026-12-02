package com.mindtravel.reduction.plugin.tool.zhihu

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZhihuPluginTest {
    @Test
    fun zhihuIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "zhihu")
        assertNotNull(plugin)
        assertTrue(plugin is ZhihuPlugin)
    }

    @Test
    fun itsKindIsTool() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "zhihu")
        assertEquals(PluginKind.TOOL, plugin!!.kind)
    }

    @Test
    fun itContributesNoToolsYet() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "zhihu") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertTrue(tools.isEmpty())
    }
}
