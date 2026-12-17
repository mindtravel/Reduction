package com.mindtravel.reduction.plugin.model.messages

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

internal class MessagesWire(val system: String?, val messages: JSONArray)

/**
 * Maps the host's transcript to Messages turns. Leading system messages become the request's
 * system prompt; tool results travel in a user turn, ahead of any text; neighbouring messages of
 * one role are merged because the protocol alternates roles. [replay] supplies a reply's content
 * as it was received, when the session kept it.
 */
internal fun messagesWire(messages: List<ChatMessage>, replay: (ChatMessage) -> JSONArray? = { null }): MessagesWire {
    val leading = messages.takeWhile { it.role == Role.SYSTEM }
    val turns = mutableListOf<Pair<String, MutableList<JSONObject>>>()
    fun add(role: String, blocks: List<JSONObject>) {
        if (blocks.isEmpty()) return
        if (turns.lastOrNull()?.first == role) turns.last().second += blocks else turns += role to blocks.toMutableList()
    }
    fun text(value: String) = JSONObject().put("type", "text").put("text", value)
    for (message in messages.drop(leading.size)) when (message.role) {
        // A later system message keeps its place in the conversation as user text.
        Role.SYSTEM -> add("user", listOf(text(message.content.orEmpty())))
        Role.USER -> add("user", message.images.map { image ->
            JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64")
                .put("media_type", image.mediaType).put("data", image.base64))
        } + text(message.content.orEmpty()))
        Role.TOOL -> add("user", listOf(JSONObject().put("type", "tool_result").put("tool_use_id", message.toolCallId)
            .apply { if (!message.content.isNullOrEmpty()) put("content", message.content) }))
        Role.ASSISTANT -> add("assistant", replay(message)?.let { kept -> (0 until kept.length()).map(kept::getJSONObject) }
            ?: (listOfNotNull(message.content?.takeIf(String::isNotBlank)?.let(::text)) + message.toolCalls.map { call ->
                JSONObject().put("type", "tool_use").put("id", call.id).put("name", call.name)
                    .put("input", runCatching { JSONObject(call.arguments) }.getOrElse { JSONObject() })
            }))
    }
    val wire = JSONArray()
    for ((role, blocks) in turns) {
        // Tool results must open their user turn.
        val ordered = if (role == "user") blocks.sortedBy { if (it.optString("type") == "tool_result") 0 else 1 } else blocks
        wire.put(JSONObject().put("role", role).put("content", JSONArray(ordered)))
    }
    return MessagesWire(leading.joinToString("\n\n") { it.content.orEmpty() }.takeIf(String::isNotBlank), wire)
}

internal fun toolWire(tool: ToolSpec): JSONObject {
    val function = tool.toJson().getJSONObject("function")
    return JSONObject().put("name", tool.name).apply {
        function.optString("description").takeIf(String::isNotBlank)?.let { put("description", it) }
        put("input_schema", function.optJSONObject("parameters") ?: JSONObject().put("type", "object").put("properties", JSONObject()))
    }
}

private val messageStop = Regex("\"type\"\\s*:\\s*\"message_stop\"")

/** This protocol ends a stream with its own event, not a `[DONE]` sentinel. */
internal fun endsMessageStream(line: String) = line.startsWith("data:") && messageStop.containsMatchIn(line)
