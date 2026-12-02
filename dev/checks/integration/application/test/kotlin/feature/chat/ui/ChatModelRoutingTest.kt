package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.plugin.standard.chat.conversation.usesDeepSeekCache

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatModelRoutingTest {
    @Test
    fun onlyActualDeepSeekModelsUseTheCacheBudget() {
        assertTrue(usesDeepSeekCache("deepseek-flash"))
        assertTrue(usesDeepSeekCache("deepseek-v4-pro"))
        assertFalse(usesDeepSeekCache("gpt-6.2-astra-dot"))
    }
}
