package com.mindtravel.reduction.plugin.tool.email

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards
import java.io.File
import java.nio.file.Files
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
    fun itContributesNoToolsWithoutHostServices() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "email") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertTrue(tools.isEmpty())
    }

    @Test
    fun itContributesTheEmailToolWhenServicesArePresent() {
        val plugin = EmailPlugin()
        val tools = plugin.tools(
            PluginContext(
                CancelSignal(),
                mapOf(
                    IntegrationConfig::class.java to config(),
                    ProgramCards::class.java to ProgramCards { _, _, _ -> },
                ),
            ),
        )
        assertEquals(listOf("email"), tools.map { it.spec.name })
    }

    @Test
    fun itContributesNothingWhenCardsAreMissing() {
        val plugin = EmailPlugin()
        val tools = plugin.tools(
            PluginContext(CancelSignal(), mapOf(IntegrationConfig::class.java to config())),
        )
        assertEquals(emptyList<String>(), tools.map { it.spec.name })
    }

    private fun config() = IntegrationConfig(
        File(Files.createTempDirectory("email-plugin").toFile(), "integrations.json"),
    )
}
