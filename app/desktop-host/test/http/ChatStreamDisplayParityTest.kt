package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.app.desktop.ChatStreamState

import com.mindtravel.reduction.core.events.NativeEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A reconnect must present the same playback phase as the live UI event handlers. */
class ChatStreamDisplayParityTest {
    private fun history() = JSONArray().put(JSONObject().put("id", "origin").put("role", "user")
        .put("content", "question").put("at", 1))

    @Test fun snapshotAfterTtsStartKeepsTheLivePlaybackStatus() {
        val state = ChatStreamState()
        state.accept(NativeEvent.ReplyBegin("reply", "question", "origin"))
        state.accept(NativeEvent.ChatToken("reply", "body"))
        state.accept(NativeEvent.TtsStart("reply"))
        val snapshot = state.snapshot(history())
        assertTrue(snapshot.getBoolean("speaking"))
        assertEquals("body", snapshot.getJSONObject("active").getString("content"))
        assertEquals("Reconnect must preserve the live onTtsStart display state",
            "播放中…", snapshot.getJSONObject("active").getString("status"))
    }

    @Test fun toolStartClearsPlaybackAsTheLiveViewDoes() {
        val state = ChatStreamState()
        state.accept(NativeEvent.ReplyBegin("reply", "question", "origin"))
        state.accept(NativeEvent.TtsStart("reply"))
        state.accept(NativeEvent.ToolStarted("reply", "calculator", "calculate", "{}"))
        val snapshot = state.snapshot(history())
        assertEquals("tools", snapshot.getJSONObject("active").getString("phase"))
        assertEquals("", snapshot.getJSONObject("active").getString("content"))
        assertFalse("Reconnect must not restore stale playback after the tool phase starts",
            snapshot.getBoolean("speaking"))
    }
}

