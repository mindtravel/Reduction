package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatModelRoutingTest {
    @Test
    fun onlyCatalogueProvidersDeclaringPromptCachePriceIt() {
        val providers = ModelPlugins.providers
        assertTrue("A provider must price a prompt cache", providers.any { it.promptCache })
        assertTrue("A provider without prompt cache must exist", providers.any { !it.promptCache })
        for (provider in providers.filter { it.promptCache }) {
            assertTrue("${provider.id} prices a prompt cache only at an official endpoint",
                provider.officialBaseUrls.isNotEmpty())
        }
    }
}
