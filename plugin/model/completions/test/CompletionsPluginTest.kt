package com.mindtravel.reduction.plugin.model.completions

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.RoutingChatGateway
import org.junit.Assert.assertEquals
import org.junit.Test

class CompletionsPluginTest {
    private fun request(plugin: String) = ChatRequest("fixture-key", "fixture-model",
        listOf(ChatMessage(Role.USER, "fixture")), emptyList(),
        modelPlugin = plugin, apiBase = "http://127.0.0.1:9/v1")

    @Test fun servesCatalogueAndCustomProvidersWithoutAVendorPlugin() {
        val plugin = CompletionsPlugin()
        assertEquals(emptySet<String>(), plugin.providers)
        assertEquals(setOf("completions"), plugin.adapters)
        val gateway = RoutingChatGateway.installed(listOf(plugin))
        val catalogue = ModelPlugins.providers.first { it.adapter == "completions" }
        for (provider in listOf(catalogue.id, "ws-custom")) {
            gateway.openModelSession(request(provider)).close()
        }
    }
}
