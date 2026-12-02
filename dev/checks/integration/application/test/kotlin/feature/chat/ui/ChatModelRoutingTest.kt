package com.mindtravel.reduction.feature.chat.ui

import com.mindtravel.reduction.standard.chat.conversation.usesDeepSeekCache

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
