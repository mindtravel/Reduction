package com.mindtravel.reduction.checks.application.plugin

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.DevicePlugin
import com.mindtravel.reduction.runtime.loading.plugin.Plugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.model.ModelPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ServiceLoader

/**
 * The plugin registry is the host's boundary with every installed plugin. A plugin is created
 * per host, so two instances must behave the same and must not share mutable object state.
 * This observes the real ServiceLoader registry instead of a hand-maintained class list.
 */
class RegistryStatelessnessTest {
    private fun contexts() = listOf(
        PluginContext(CancelSignal()),
        PluginContext(CancelSignal(), mapOf(String::class.java to "second-host")),
    )

    @Test fun everyRegisteredPluginInstantiatesTwiceWithTheSameSurface() {
        val registered = ServiceLoader.load(Plugin::class.java, javaClass.classLoader).toList()
            .distinctBy { it.javaClass.name }
        assertTrue("the check classpath must contain the production plugin registry", registered.isNotEmpty())
        // The registry spans every plugin family. A missing project dependency would silently
        // shrink the set, so anchor the families this check is expected to cover.
        val ids = registered.map { it.id }.toSet()
        assertTrue("registered plugin families: $ids", ids.containsAll(setOf(
            "deepseek", "completions", "mika-phone", "tailscale",
            "github", "email", "wechat", "zhihu", "search", "article", "calculator",
            "arxiv", "alphaxiv", "cards", "chat", "settings", "tasks", "voice")))
        val (hostA, hostB) = contexts()
        for (plugin in registered) {
            val name = plugin.javaClass.name
            val first = plugin.javaClass.getDeclaredConstructor().newInstance()
            val second = plugin.javaClass.getDeclaredConstructor().newInstance()
            assertNotSame(name, first, second)
            assertEquals(name + " metadata", first.metadata(), second.metadata())
            assertEquals(name + " capabilities", first.capabilities, second.capabilities)
            assertEquals(name + " declared tools", first.tools, second.tools)
            assertEquals(name + " default", first.defaultEnabled, second.defaultEnabled)
            assertEquals(name + " exclusive group", first.exclusiveGroup, second.exclusiveGroup)

            if (first is ToolPlugin && second is ToolPlugin) {
                val surface = first.tools(hostA).map { it.spec.name }
                assertEquals(name + " first/second tool surface", surface, second.tools(hostB).map { it.spec.name })
                assertEquals(name + " repeated call", surface, first.tools(hostB).map { it.spec.name })
            }
            if (first is DevicePlugin && second is DevicePlugin) {
                assertEquals(name + " device tool surface",
                    first.tools(hostA).map { it.spec.name }, second.tools(hostB).map { it.spec.name })
            }
            if (first is ModelPlugin && second is ModelPlugin) {
                assertEquals(name + " providers", first.providers, second.providers)
                assertEquals(name + " adapters", first.adapters, second.adapters)
                assertEquals(name + " host instructions", first.hostInstructions, second.hostInstructions)
            }
        }
    }
}
