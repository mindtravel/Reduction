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
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class CodexSessionBenchmarkTest {
    private val tools = listOf(
        ToolSpec("lookup", "查询资料", listOf(ToolParam("round", "轮次"))),
        ToolSpec("remember", "记录结果", listOf(ToolParam("round", "轮次"))),
        ToolSpec("finish", "提交结果", listOf(ToolParam("round", "轮次")))
    )

    private fun fixture(folder: File, scenario: JSONObject): File {
        val source = File("test/fixtures/codex_app_server.py")
        check(source.isFile) { "fixture missing at ${source.absolutePath}" }
        File(folder, "codex_app_server.py").writeText(source.readText())
        val executable = File(folder, "codex.exe")
        executable.writeText("#!/bin/sh\nexec python3 \"\$(dirname \"\$0\")/codex_app_server.py\" \"\$@\"\n")
        Files.setPosixFilePermissions(executable.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        val environment = JSONObject()
            .put("features", JSONObject(CodexWire.disabled.associateWith { false }))
            .put("web_search", "disabled")
            .put("model_provider", "openai")
            .put("chatgpt_base_url", "https://chatgpt.com/backend-api/")
            .put("notify", JSONArray())
            .put("mcp_servers", JSONObject())
            .put("plugins", JSONObject())
        scenario.put("config", environment)
            .put("final", "完成")
            .put("legacyTools", 10)
            .put("turns", JSONArray(listOf(JSONArray(List(10) { tools[it % tools.size].name }))))
        File(folder, "fixture_config.json").writeText(scenario.toString())
        return executable
    }

    private fun trace(folder: File): JSONArray {
        val rows = JSONArray()
        val file = File(folder, "trace.jsonl")
        if (file.isFile) for (line in file.readLines()) if (line.isNotBlank()) rows.put(JSONObject(line))
        return rows
    }

    @Test fun baselineSyntheticConversation() {
        val folder = Files.createTempDirectory("codex-baseline-").toFile().canonicalFile
        try {
            val executable = fixture(folder, JSONObject())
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
            val rows = trace(folder)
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
            val measurements = JSONObject()
                .put("label", "baseline")
                .put("streamCalls", streamCalls)
                .put("toolCalls", toolCalls)
                .put("processStarts", starts.size)
                .put("threads", threads.size)
                .put("turnStarts", turns.size)
                .put("maxToolCallsPerTurn", turns.maxOfOrNull { it.optInt("toolCalls") } ?: 0)
                .put("handshakeBytesPerProcess", recvs.filter { it.optString("method") in handshake }.sumOf { it.optInt("bytes") })
                .put("rounds", rounds)
                .put("processIds", JSONArray(starts.map { it.optInt("pid") }.distinct()))
            File("build/codex-session-benchmark.json").writeText(JSONObject().put("baseline", measurements).toString())
            println("CODEX_BASELINE " + measurements.toString())
            assertTrue("baseline starts at least one process per model response", starts.size >= streamCalls)
            assertEquals(10, toolCalls)
            assertEquals(1, measurements.getInt("maxToolCallsPerTurn"))
            assertFalse("baseline does not declare dynamic tools", threads.any { it.optBoolean("dynamic") })
            assertTrue("bytes grow with replayed history", rounds.getJSONObject("11").getInt("bytes") >
                rounds.getJSONObject("1").getInt("bytes"))
            assertTrue("baseline checks the account again every process",
                recvs.count { it.optString("method") == "account/read" } >= starts.size)
        } finally {
            folder.deleteRecursively()
        }
    }
}
