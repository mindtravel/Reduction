package com.mindtravel.reduction.runtime.loading.plugin

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class PluginsTest {
    private class Tools(override val id: String) : ToolPlugin {
        override fun tools(context: PluginContext): List<ChatTool> = emptyList()
    }
    private class Other(override val id: String, override val kind: PluginKind) : Plugin

    @Test fun pluginsAreAddressedByKindAndIdInRegistrationOrder() {
        val search = Tools("search"); val github = Tools("github"); val skin = Other("github", PluginKind.SKIN)
        val plugins = Plugins(listOf(search, github, skin))
        assertEquals(listOf(search, github, skin), plugins.all)
        assertEquals(listOf(search, github), plugins.of(ToolPlugin::class.java))
        assertSame(github, plugins.find(PluginKind.TOOL, "github"))
        assertSame(skin, plugins.find(PluginKind.SKIN, "github"))
        assertNull(plugins.find(PluginKind.MODEL, "github"))
    }

    @Test fun twoPluginsOfOneKindCannotShareAnId() {
        val error = assertThrows(IllegalArgumentException::class.java) { Plugins(listOf(Tools("search"), Tools("search"))) }
        assertEquals("Duplicate plugin: tool/search", error.message)
    }

    @Test fun anIdMustBeADirectoryName() {
        for (id in listOf("", "Search", "9lives", "a/b", "a b", "x".repeat(65)))
            assertThrows(id, IllegalArgumentException::class.java) { Plugins(listOf(Tools(id))) }
        Plugins(listOf(Tools("black_minimal"), Tools("agent-company")))
    }

    @Test fun aMissingHostServiceIsReportedAsUnavailableAndAnOfferedOneIsReturned() {
        val offered = StringBuilder("host")
        val context = PluginContext(CancelSignal(), mapOf(StringBuilder::class.java to offered))
        assertSame(offered, context.require(StringBuilder::class.java))
        assertNull(context.find(Runnable::class.java))
        val error = assertThrows(PluginUnavailable::class.java) { context.require(Runnable::class.java) }
        assertEquals("This host does not provide Runnable", error.message)
    }

    @Test fun discoveryFindsNothingOnAClasspathWithoutRegistrations() {
        assertEquals(emptyList<Plugin>(), Plugins.discover(ClassLoader.getPlatformClassLoader()).all)
    }
}
