package com.mindtravel.reduction.plugin.tool.calculator

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalculatorPluginTest {
    @Test
    fun theCalculatorIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "calculator")
        assertNotNull(plugin)
        assertTrue(plugin is CalculatorPlugin)
    }

    @Test
    fun itContributesExactlyTheCalculatorTool() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "calculator") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertEquals(listOf("calculator"), tools.map { it.spec.name })
    }

    @Test
    fun theContributedToolEvaluatesAnExpression() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "calculator") as ToolPlugin
        val tool = plugin.tools(PluginContext(CancelSignal())).single()
        assertEquals("7", tool.execute("{\"expression\":\"1+2*3\"}"))
    }
}
