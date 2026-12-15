package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.runtime.api.events.NativeEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Display state only. PageLink owns its lock; this never runs a task, reads storage or replays audio. */
internal class ChatStreamState(private val playingId: () -> String? = { null }) {
    var epoch: String = UUID.randomUUID().toString(); private set
    var sequence = 0L; private set
    var historyRevision = 0L; private set
    private var active: Active? = null

    private class Active(val id: String, val origin: String) {
        val content = StringBuilder()
        var phase = "thinking"
        var status = "思考中…"
        val tools = mutableListOf<JSONObject>()
        fun json() = JSONObject().put("id", id).put("originMessageId", origin)
            .put("content", content.toString()).put("phase", phase).put("status", status)
            .put("tools", JSONArray(tools.map { JSONObject(it.toString()) }))
    }

    fun accept(event: NativeEvent): JSONObject {
        if (sequence == 9_007_199_254_740_991L) { epoch = UUID.randomUUID().toString(); sequence = 0 }
        sequence++
        when (event) {
            is NativeEvent.ReplyBegin -> begin(event.id, event.originMessageId)
            is NativeEvent.AgentReplyBegin -> begin(event.id, event.originMessageId)
            is NativeEvent.ChatToken -> current(event.id)?.apply {
                content.append(event.token); phase = "text"; status = if (playingId() != null) "播放中…" else "回复中…"
            }
            is NativeEvent.Status -> current(event.id)?.status = event.status
            is NativeEvent.ToolStarted -> current(event.id)?.apply {
                content.setLength(0); phase = "tools"
                status = when (event.name) { "web_search" -> "联网搜索中…"; else -> "使用工具…" }
                tools += JSONObject().put("name", event.name).put("summary", event.summary)
                    .put("argumentsJson", event.argumentsJson).put("state", "running")
            }
            is NativeEvent.ToolFinished -> current(event.id)?.apply {
                tools.firstOrNull { it.getString("name") == event.name && it.getString("state") == "running" }?.apply {
                    put("state", if (event.success) "done" else "failed")
                    put("durationMs", event.durationMs); put("result", event.result)
                }
                status = if (event.success) "工具完成，继续回答…" else "工具失败，继续回答…"
            }
            is NativeEvent.ChatDone -> finish(event.id)
            is NativeEvent.ChatError -> finish(event.id)
            is NativeEvent.ChatAborted -> finish(event.id)
            is NativeEvent.TtsStart -> {
                if (playingId() != null) active?.status = "播放中…"
            }
            is NativeEvent.TtsDone, is NativeEvent.TtsError, is NativeEvent.TtsStopped -> Unit
            is NativeEvent.HistoryChanged -> if (active == null) historyRevision++
            else -> Unit
        }
        return JSONObject().put("fn", event.wire).put("args", JSONArray(event.arguments.toList()))
            .put("epoch", epoch).put("sequence", sequence).apply {
                when (event) {
                    is NativeEvent.ReplyBegin -> putOpt("originMessageId", event.originMessageId)
                    is NativeEvent.AgentReplyBegin -> putOpt("originMessageId", event.originMessageId)
                    else -> Unit
                }
                put("playingId", playingId() ?: JSONObject.NULL)
            }
    }

    private fun begin(id: String, origin: String?) {
        active = Active(id, origin.orEmpty()); historyRevision++
    }
    private fun current(id: String) = active?.takeIf { it.id == id }
    private fun finish(id: String): Boolean {
        if (current(id) == null) return false
        active = null; historyRevision++; return true
    }

    fun snapshot(history: JSONArray): JSONObject {
        val reply = active
        val baseline = if (reply == null) history else {
            val originIndex = if (reply.origin.isEmpty()) null else (0 until history.length()).firstOrNull { index ->
                history.getJSONObject(index).optString("id") == reply.origin &&
                    history.getJSONObject(index).optString("role") == "user"
            }
            check(reply.origin.isEmpty() || originIndex != null) { "进行中回复缺少原始用户消息" }
            if (originIndex == null) history else JSONArray().apply {
                for (index in 0..originIndex) put(history.get(index))
                for (index in originIndex + 1 until history.length()) {
                    val row = history.getJSONObject(index)
                    if (row.optString("role") == "user") put(history.get(index))
                }
            }
        }
        val playing = playingId()
        return JSONObject().put("signal", "chatSnapshot").put("epoch", epoch).put("sequence", sequence)
            .put("history", JSONArray(baseline.toString())).put("active", reply?.json() ?: JSONObject.NULL)
            .put("playingId", playing ?: JSONObject.NULL)
    }
}
