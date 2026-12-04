package com.mindtravel.reduction.plugin.tool.wechat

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

class WeChatPluginTest {
    @Test
    fun weChatIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "wechat")
        assertNotNull(plugin)
        assertTrue(plugin is WeChatPlugin)
    }

    @Test
    fun itsKindIsTool() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "wechat")
        assertEquals(PluginKind.TOOL, plugin!!.kind)
    }

    @Test
    fun itContributesNoToolsWithoutHostServices() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "wechat") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertTrue(tools.isEmpty())
    }

    @Test
    fun itContributesTheWeChatToolWhenServicesArePresent() {
        val plugin = WeChatPlugin()
        val tools = plugin.tools(
            PluginContext(
                CancelSignal(),
                mapOf(
                    IntegrationConfig::class.java to config(),
                    ProgramCards::class.java to ProgramCards { _, _, _ -> },
                ),
            ),
        )
        assertEquals(listOf("wechat"), tools.map { it.spec.name })
    }

    @Test
    fun itContributesNothingWhenCardsAreMissing() {
        val plugin = WeChatPlugin()
        val tools = plugin.tools(
            PluginContext(CancelSignal(), mapOf(IntegrationConfig::class.java to config())),
        )
        assertEquals(emptyList<String>(), tools.map { it.spec.name })
    }

    private fun config() = IntegrationConfig(
        File(Files.createTempDirectory("wechat-plugin").toFile(), "integrations.json"),
    )
}
