package com.mindtravel.reduction.plugin.model.chatgpt

import com.mindtravel.reduction.plugin.model.support.CodexGateway
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelTransport
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.model.ModelTransports
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGptPluginTest {
    private val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.MODEL, "chatgpt") as ModelPlugin

    @Test fun chatGptIsDiscoveredAsTheVendorOfBothGptProviders() {
        assertTrue(plugin is ChatGptPlugin)
        assertEquals(setOf("chatgpt", "codex"), plugin.providers)
        assertEquals(emptySet<String>(), plugin.adapters)
    }

    @Test fun theDirectApiNeedsNoHostConnection() {
        assertNotNull(plugin.gateway("chatgpt", PluginContext(CancelSignal())))
    }

    @Test fun hostedModelsAreOfferedOnlyWhereTheHostReachesCodex() {
        assertNull(plugin.gateway("codex", PluginContext(CancelSignal())))
        assertNull(plugin.gateway("codex", PluginContext(CancelSignal(), mapOf(ModelTransports::class.java to ModelTransports()))))
        val send: ModelTransport = { _, _, _ -> error("not sent") }
        val services = mapOf<Class<*>, Any>(ModelTransports::class.java to ModelTransports(codex = send))
        assertTrue(plugin.gateway("codex", PluginContext(CancelSignal(), services)) is CodexGateway)
    }
}
