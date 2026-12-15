package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CodexSessionBenchmarkTest {
    private val tools = listOf(
        ToolSpec("lookup", "查询资料", listOf(ToolParam("round", "轮次", jsonType = com.mindtravel.reduction.runtime.api.model.JsonType.Integer))),
        ToolSpec("remember", "记录结果", listOf(ToolParam("round", "轮次", jsonType = com.mindtravel.reduction.runtime.api.model.JsonType.Integer))),
        ToolSpec("finish", "提交结果", listOf(ToolParam("round", "轮次", jsonType = com.mindtravel.reduction.runtime.api.model.JsonType.Integer)))
    )

    @Test fun persistentSyntheticConversation() {
        val messagesPerTurn = 5
        val toolsPerMessage = 2
        val scenario = JSONObject()
            .put("turns", JSONArray((1..messagesPerTurn).map {
                JSONArray((0 until toolsPerMessage).map { index -> tools[index % 2].name })
            }))
            .put("legacyTools", messagesPerTurn * toolsPerMessage)
            .put("final", "完成")
        CodexFixture.create(scenario).use { fixture ->
            val executable = fixture.executable
            val messages = mutableListOf(ChatMessage(Role.SYSTEM, "你是用于测试的助手。"))
            var streamCalls = 0
            var toolCalls = 0
            CodexModelSession(executable, ModelCapabilities.received(listOf("text"), "discovered"), "default").use { session ->
                for (messageIndex in 1..messagesPerTurn) {
                    messages += ChatMessage(Role.USER, "消息 $messageIndex")
                    repeat(toolsPerMessage) { toolIndex ->
                        streamCalls++
                        val events = mutableListOf<ChatStreamEvent>()
                        session.stream(ModelInput(messages.toList(), tools, requirement = ToolRequirement.AUTO,
                            cancellation = CancelSignal()), { events += it })
                        val delta = events.filterIsInstance<ChatStreamEvent.ToolCallDelta>().single()
                        val call = ToolCall(delta.id ?: error("missing call id"), delta.name ?: error("missing name"), delta.arguments.orEmpty())
                        toolCalls++
                        messages += ChatMessage(Role.ASSISTANT, null, listOf(call))
                        messages += ChatMessage(Role.TOOL, "结果 ${messageIndex}-${toolIndex + 1}", toolCallId = call.id)
                    }
                    streamCalls++
                    val finish = mutableListOf<ChatStreamEvent>()
                    session.stream(ModelInput(messages.toList(), tools, requirement = ToolRequirement.AUTO,
                        cancellation = CancelSignal()), { finish += it })
                    assertEquals(ChatStreamEvent.Content("完成"), finish.first())
                    messages += ChatMessage(Role.ASSISTANT, "完成")
                }
            }
            val rows = JSONArray(fixture.trace())
            val events = (0 until rows.length()).map { rows.getJSONObject(it) }
            val starts = events.filter { it.optString("event") == "start" }
            val recvs = events.filter { it.optString("event") == "recv" }
            val threads = events.filter { it.optString("event") == "thread" }
            val turns = events.filter { it.optString("event") == "turn" }
            val turnRequests = recvs.filter { it.optString("method") == "turn/start" }
            val injectRequests = recvs.filter { it.optString("method") == "thread/inject_items" }
            val handshake = setOf("initialize", "initialized", "account/read", "config/read", "thread/start")
            val messageStarts = JSONArray()
            for ((index, request) in turnRequests.withIndex()) {
                val input = request.getJSONArray("input")
                val text = input.getJSONObject(0).getString("text")
                val previous = (1..index).map { "消息 $it" }.filter { it != text }
                assertTrue("message $index sent earlier history in new input", previous.none { text.contains(it) })
                messageStarts.put(JSONObject().put("message", index + 1).put("text", text)
                    .put("bytes", request.optInt("bytes")))
            }
            val startBytes = (0 until messageStarts.length()).map { messageStarts.getJSONObject(it).getInt("bytes") }
            val measurements = JSONObject()
                .put("label", "persistent")
                .put("environment", "model-session")
                .put("messages", messagesPerTurn)
                .put("toolsPerMessage", toolsPerMessage)
                .put("streamCalls", streamCalls)
                .put("toolCalls", toolCalls)
                .put("processStarts", starts.size)
                .put("threads", threads.size)
                .put("turnStarts", turns.size)
                .put("injectItems", injectRequests.size)
                .put("maxToolCallsPerTurn", turns.maxOfOrNull { it.optInt("toolCalls") } ?: 0)
                .put("handshakeBytesTotal", recvs.filter { it.optString("method") in handshake }.sumOf { it.optInt("bytes") })
                .put("messageStarts", messageStarts)
                .put("messageBytesMin", startBytes.minOrNull() ?: 0)
                .put("messageBytesMax", startBytes.maxOrNull() ?: 0)
                .put("processIds", JSONArray(starts.map { it.optInt("pid") }.distinct()))
            File("build/codex-session-benchmark.json").writeText(JSONObject().put("persistent", measurements).toString())
            println("CODEX_PERSISTENT " + measurements.toString())
            assertEquals("one resident process for the role", 1, starts.size)
            assertEquals(1, threads.size)
            assertEquals(messagesPerTurn, turns.size)
            assertTrue("history is injected at most once", injectRequests.size <= 1)
            assertTrue("each message runs multiple tool calls in one Codex turn", measurements.getInt("maxToolCallsPerTurn") == toolsPerMessage)
            assertEquals(messagesPerTurn * toolsPerMessage, toolCalls)
            assertTrue("dynamic tools declared", threads[0].optBoolean("dynamic"))
            assertTrue("new messages do not grow with history", (startBytes.maxOrNull() ?: Int.MAX_VALUE) <= (startBytes.minOrNull() ?: 0) + 32)
            assertTrue("handshake bytes reported", measurements.getInt("handshakeBytesTotal") > 0)
        }
    }
}
