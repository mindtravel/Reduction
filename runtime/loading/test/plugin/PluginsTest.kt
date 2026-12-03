package com.mindtravel.reduction.runtime.loading.plugin

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.json.JSONArray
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

    @Test fun metadataReportsWhatTheHostNeedsBeforeUse() {
        val plugin = object : ToolPlugin {
            override val id = "search"
            override val capabilities = setOf("web-search")
            override val tools = listOf("web_search")
            override val defaultEnabled = false
            override val exclusiveGroup = "network"
            override fun tools(context: PluginContext): List<ChatTool> = emptyList()
        }
        assertEquals(PluginMetadata("search", PluginKind.TOOL, setOf("web-search"),
            listOf("web_search"), false, "network"), plugin.metadata())
    }

    @Test fun theHostCreatesAPluginByKindAndIdForItsContract() {
        val tools = Tools("search")
        val host = PluginHost(Plugins(listOf(tools)), ClassLoader.getPlatformClassLoader())
        val context = PluginContext(CancelSignal())
        assertSame(tools, host.create(PluginKind.TOOL, "search", context))
        assertSame(tools, host.create(PluginKind.TOOL, "search", context, ToolPlugin::class.java))
        assertThrows(PluginUnavailable::class.java) { host.create(PluginKind.TOOL, "missing", context) }
    }

    @Test fun aHostWithoutAPackagedCatalogueAssemblesOneFromPluginMetadata() {
        val plugin = object : ToolPlugin {
            override val id = "search"
            override val capabilities = setOf("web-search")
            override val tools = listOf("web_search")
            override val exclusiveGroup = "network"
            override fun tools(context: PluginContext): List<ChatTool> = emptyList()
        }
        val host = PluginHost(Plugins(listOf(plugin)), ClassLoader.getPlatformClassLoader())
        val rows = JSONArray(host.catalog("tool")!!)
        val row = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == "search" }
        assertEquals("search", row.getString("id"))
        assertEquals("tool", row.getString("kind"))
        assertEquals(listOf("web_search"), row.getJSONArray("tools").let { array -> (0 until array.length()).map(array::getString) })
        assertEquals(true, row.getBoolean("default"))
        assertEquals("network", row.getString("exclusiveGroup"))
    }
}
