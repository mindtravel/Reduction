package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelBindingTest {
    private fun request(plugin: String) = ChatRequest("", "fixture-model",
        listOf(ChatMessage(Role.USER, "fixture")), emptyList(), modelPlugin = plugin)

    @Test fun `a blank provider names the missing setting`() {
        val failure = assertThrows(ApiException::class.java) { modelBinding(request("")) }
        assertTrue(failure.message.orEmpty().contains("模型插件"))
    }

    @Test fun `a configured provider keeps its own id`() {
        assertEquals("fixture", modelBinding(request("fixture")).provider)
    }
}
