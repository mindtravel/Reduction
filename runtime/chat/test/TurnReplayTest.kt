package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TurnReplayTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun recordsDispatchedInputAndIndexesTaskWithoutCredentials() {
        val root = temporary.root
        val request = ChatRequest("secret-value-123", "fixture", listOf(ChatMessage(Role.USER,
            "keep marker; password=canary123 and secret-value-123")), emptyList(), turnId = "session-1")
        val turn = TurnReplay(root).begin(request)
        turn.request(1, 1, request)
        turn.executing { TurnReplay.allocated(12, "attempt-fixture") }
        turn.event("tool_result", 1, JSONObject().put("result", """{"apiKey":"nested-canary"}"""))
        val index = JSONObject(root.resolve("tasks/12").listFiles()!!.single().readText())
        val lines = root.resolve("turns/" + index.getString("turn") + ".jsonl").readLines()
        assertEquals(listOf("request", "tool_result"), lines.map { JSONObject(it).getString("type") })
        assertTrue(lines.first().contains("keep marker"))
        for (secret in listOf("secret-value-123", "canary123", "nested-canary")) assertFalse(lines.any { it.contains(secret) })
    }
}
