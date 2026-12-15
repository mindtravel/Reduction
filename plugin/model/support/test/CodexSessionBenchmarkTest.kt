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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CodexSessionBenchmarkTest {
    private val tools = listOf(
        ToolSpec("lookup", "查询资料", listOf(ToolParam("round", "轮次"))),
        ToolSpec("remember", "记录结果", listOf(ToolParam("round", "轮次"))),
        ToolSpec("finish", "提交结果", listOf(ToolParam("round", "轮次")))
    )

    @Test fun persistentSyntheticConversation() {
        val scenario = JSONObject()
            .put("turns", JSONArray(listOf(JSONArray(List(10) { tools[it % tools.size].name }))))
            .put("legacyTools", 10)
            .put("final", "完成")
        CodexFixture.create(scenario).use { fixture ->
            val executable = fixture.executable
            val messages = mutableListOf(
                ChatMessage(Role.SYSTEM, "你是用于测试的助手。"),
                ChatMessage(Role.USER, "完成十轮查询，每轮调用一次工具。")
            )
            var streamCalls = 0
            var toolCalls = 0
            CodexModelSession(executable, ModelCapabilities.received(listOf("text"), "discovered"), "default").use { session ->
                while (true) {
                    streamCalls++
                    val events = mutableListOf<ChatStreamEvent>()
                    session.stream(ModelInput(messages.toList(), tools, requirement = ToolRequirement.AUTO,
                        cancellation = CancelSignal()), { events += it })
                    val content = StringBuilder()
                    val calls = mutableListOf<ToolCall>()
                    for (event in events) when (event) {
                        is ChatStreamEvent.Content -> content.append(event.text)
                        is ChatStreamEvent.ToolCallDelta -> calls += ToolCall(
                            event.id ?: error("missing call id"), event.name ?: error("missing name"), event.arguments.orEmpty()
                        )
                        else -> Unit
                    }
                    if (calls.isEmpty()) {
                        messages += ChatMessage(Role.ASSISTANT, content.toString())
                        break
                    }
                    toolCalls += calls.size
                    messages += ChatMessage(Role.ASSISTANT, content.toString().ifEmpty { null }, calls)
                    for (call in calls) messages += ChatMessage(Role.TOOL, "结果 ${call.id}", toolCallId = call.id)
                    check(streamCalls < 20) { "conversation did not finish" }
                }
            }
            val rows = JSONArray(fixture.trace())
            val starts = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.optString("event") == "start" }
            val recvs = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.optString("event") == "recv" }
            val threads = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.optString("event") == "thread" }
            val turns = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.optString("event") == "turn" }
            val handshake = setOf("initialize", "initialized", "account/read", "config/read", "thread/start")
            val rounds = JSONObject()
            for (round in 1..streamCalls) {
                val items = recvs.filter { it.optInt("round") == round }
                rounds.put(round.toString(), JSONObject()
                    .put("bytes", items.sumOf { it.optInt("bytes") })
                    .put("handshakeBytes", items.filter { it.optString("method") in handshake }.sumOf { it.optInt("bytes") })
                    .put("methods", JSONArray(items.mapNotNull { item -> item.optString("method").takeIf(String::isNotBlank) }))
                    .put("requests", items.count { it.optString("kind") == "request" || it.optString("kind") == "notification" }))
            }
            val laterBytes = (2..streamCalls).map { rounds.getJSONObject(it.toString()).getInt("bytes") }
            val measurements = JSONObject()
                .put("label", "persistent")
                .put("streamCalls", streamCalls)
                .put("toolCalls", toolCalls)
                .put("processStarts", starts.size)
                .put("threads", threads.size)
                .put("turnStarts", turns.size)
                .put("maxToolCallsPerTurn", turns.maxOfOrNull { it.optInt("toolCalls") } ?: 0)
                .put("handshakeBytesTotal", recvs.filter { it.optString("method") in handshake }.sumOf { it.optInt("bytes") })
                .put("laterRoundBytesMin", laterBytes.minOrNull() ?: 0)
                .put("laterRoundBytesMax", laterBytes.maxOrNull() ?: 0)
                .put("rounds", rounds)
                .put("processIds", JSONArray(starts.map { it.optInt("pid") }.distinct()))
            File("build/codex-session-benchmark.json").writeText(JSONObject().put("persistent", measurements).toString())
            println("CODEX_PERSISTENT " + measurements.toString())
            assertEquals("one resident process for the role", 1, starts.size)
            assertEquals(1, threads.size)
            assertEquals(1, turns.size)
            assertTrue("one Codex turn runs multiple tool calls", measurements.getInt("maxToolCallsPerTurn") >= 10)
            assertEquals(10, toolCalls)
            assertTrue("dynamic tools declared", threads[0].optBoolean("dynamic"))
            assertTrue("later rounds do not grow with history", (laterBytes.maxOrNull() ?: Int.MAX_VALUE) <= laterBytes.minOrNull()!! + 32)
            assertTrue("later rounds send no handshake", (2..streamCalls).all {
                rounds.getJSONObject(it.toString()).getInt("handshakeBytes") == 0
            })
            assertTrue("handshake bytes reported", measurements.getInt("handshakeBytesTotal") > 0)
        }
    }
}
