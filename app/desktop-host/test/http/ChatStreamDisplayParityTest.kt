package com.mindtravel.reduction.app.desktophost.http



import com.mindtravel.reduction.runtime.api.events.NativeEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A reconnect must present the same playback phase as the live UI event handlers. */
class ChatStreamDisplayParityTest {
    private fun history() = JSONArray().put(JSONObject().put("id", "origin").put("role", "user")
        .put("content", "question").put("at", 1))

    @Test fun snapshotAfterTtsStartKeepsTheLivePlaybackStatus() {
        var playing: String? = null
        val state = ChatStreamState { playing }
        state.accept(NativeEvent.ReplyBegin("reply", "question", "origin"))
        state.accept(NativeEvent.ChatToken("reply", "body"))
        playing = "reply"
        state.accept(NativeEvent.TtsStart("reply"))
        val snapshot = state.snapshot(history())
        assertEquals("reply", snapshot.getString("playingId"))
        assertEquals("body", snapshot.getJSONObject("active").getString("content"))
        assertEquals("Reconnect must preserve the live onTtsStart display state",
            "播放中…", snapshot.getJSONObject("active").getString("status"))
    }

    @Test fun toolStartClearsPlaybackAsTheLiveViewDoes() {
        var playing: String? = null
        val state = ChatStreamState { playing }
        state.accept(NativeEvent.ReplyBegin("reply", "question", "origin"))
        playing = "reply"
        state.accept(NativeEvent.TtsStart("reply"))
        playing = null
        state.accept(NativeEvent.ToolStarted("reply", "fixture_tool", "calculate", "{}"))
        val snapshot = state.snapshot(history())
        assertEquals("tools", snapshot.getJSONObject("active").getString("phase"))
        assertEquals("", snapshot.getJSONObject("active").getString("content"))
        assertEquals("Reconnect must not restore stale playback after the tool phase starts",
            org.json.JSONObject.NULL, snapshot.get("playingId"))
    }
}

