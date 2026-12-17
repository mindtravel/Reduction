package com.mindtravel.reduction.plugin.model.messages

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import org.json.JSONArray
import org.json.JSONObject

/** Reads one reply's server-sent events and keeps its content blocks in the order they were received. */
internal class MessagesStreamParser {
    private val blocks = sortedMapOf<Int, JSONObject>()
    private val partial = hashMapOf<Int, StringBuilder>()
    private val toolOrdinal = hashMapOf<Int, Int>()

    val hasThinking: Boolean get() = blocks.values.any { it.optString("type") in setOf("thinking", "redacted_thinking") }

    /** The reply's content, complete enough to send back as the assistant turn. */
    fun content(): JSONArray = JSONArray(blocks.values.toList())

    fun parse(line: String): List<ChatStreamEvent> {
        // The event name repeats the `type` in the data, so only data lines are read.
        if (!line.startsWith("data:")) return emptyList()
        val event = try { JSONObject(line.removePrefix("data:").trim()) }
            catch (t: Throwable) { return listOf(ChatStreamEvent.Failure("流式数据解析失败")) }
        return when (event.optString("type")) {
            "content_block_start" -> start(event.optInt("index"), event.optJSONObject("content_block") ?: JSONObject())
            "content_block_delta" -> delta(event.optInt("index"), event.optJSONObject("delta") ?: JSONObject())
            "content_block_stop" -> stop(event.optInt("index"))
            "message_delta" -> event.optJSONObject("delta")?.takeUnless { it.isNull("stop_reason") }
                ?.let { listOf(ChatStreamEvent.Finished(finish(it.optString("stop_reason")))) }.orEmpty()
            "message_stop" -> listOf(ChatStreamEvent.Done)
            "error" -> listOf(ChatStreamEvent.Failure(event.optJSONObject("error")?.optString("message")
                ?.takeIf(String::isNotBlank) ?: "生成失败"))
            // Pings and event types added later carry nothing the host reads.
            else -> emptyList()
        }
    }

    private fun start(index: Int, block: JSONObject): List<ChatStreamEvent> {
        blocks[index] = JSONObject(block.toString())
        return when (block.optString("type")) {
            "text" -> block.optString("text").takeIf(String::isNotEmpty)?.let { listOf(ChatStreamEvent.Content(it)) }.orEmpty()
            "tool_use" -> {
                val ordinal = toolOrdinal.getOrPut(index) { toolOrdinal.size }
                listOf(ChatStreamEvent.ToolCallDelta(ordinal, block.optString("id").takeIf(String::isNotBlank),
                    block.optString("name").takeIf(String::isNotBlank), null))
            }
            else -> emptyList()
        }
    }

    private fun delta(index: Int, delta: JSONObject): List<ChatStreamEvent> {
        val block = blocks[index] ?: return emptyList()
        return when (delta.optString("type")) {
            "text_delta" -> {
                val text = delta.optString("text")
                block.put("text", block.optString("text") + text)
                if (text.isEmpty()) emptyList() else listOf(ChatStreamEvent.Content(text))
            }
            "input_json_delta" -> {
                val json = delta.optString("partial_json")
                partial.getOrPut(index) { StringBuilder() }.append(json)
                val ordinal = toolOrdinal[index]
                if (json.isEmpty() || ordinal == null) emptyList()
                else listOf(ChatStreamEvent.ToolCallDelta(ordinal, null, null, json))
            }
            "thinking_delta" -> { block.put("thinking", block.optString("thinking") + delta.optString("thinking")); emptyList() }
            "signature_delta" -> { block.put("signature", block.optString("signature") + delta.optString("signature")); emptyList() }
            else -> emptyList()
        }
    }

    private fun stop(index: Int): List<ChatStreamEvent> {
        val block = blocks[index] ?: return emptyList()
        val ordinal = toolOrdinal[index] ?: return emptyList()
        val streamed = partial[index]?.toString().orEmpty()
        if (streamed.isNotEmpty()) {
            runCatching { JSONObject(streamed) }.getOrNull()?.let { block.put("input", it) }
            return emptyList()
        }
        // The input arrived whole with the block, or the tool takes none: the host still needs JSON arguments.
        val whole = block.optJSONObject("input") ?: JSONObject().also { block.put("input", it) }
        return listOf(ChatStreamEvent.ToolCallDelta(ordinal, null, null, whole.toString()))
    }

    private fun finish(reason: String): String = when (reason) {
        "end_turn", "stop_sequence" -> "stop"
        "tool_use" -> "tool_calls"
        "max_tokens", "model_context_window_exceeded" -> "length"
        else -> reason
    }
}
