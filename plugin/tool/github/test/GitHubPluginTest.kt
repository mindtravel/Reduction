package com.mindtravel.reduction.plugin.tool.github

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GitHubPluginTest {
    @Test
    fun gitHubIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "github")
        assertNotNull(plugin)
        assertTrue(plugin is GitHubPlugin)
    }

    @Test
    fun itContributesExactlyTheRepositoryTool() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "github") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertEquals(listOf("github_repository"), tools.map { it.spec.name })
    }

    @Test
    fun theContributedToolIsBoundToTheContextCancellation() {
        val cancellation = CancelSignal()
        cancellation.cancel()
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "github") as ToolPlugin
        val tool = plugin.tools(PluginContext(cancellation)).single()
        assertThrows(IOException::class.java) {
            tool.execute("{\"query\":\"reduction\"}")
        }
    }
}
