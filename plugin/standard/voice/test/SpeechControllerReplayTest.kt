package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechControllerReplayTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Output : SpeechOutput {
        private var next = 0L
        val starts = mutableMapOf<Long, () -> Unit>()
        val dones = mutableMapOf<Long, () -> Unit>()
        override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
            val token = ++next
            starts[token] = onStart
            dones[token] = onDone
            return token
        }
        override suspend fun send(pcm: ByteArray, token: Long) = true
        override fun finish(token: Long) = Unit
        override fun stop() = Unit
    }

    @Test fun lateCallbackFromTheSameLineCannotClearItsNewPlayback() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val output = Output()
        val cache = TtsCache(temporary.newFolder())
        val gateway = object : AudioGateway {
            override fun transcribe(apiKey: String, wav: ByteArray) = ""
            override fun synthesize(apiKey: String, text: String, voice: String) = ByteArray(2400)
        }
        val settings = object : SettingsGateway {
            override fun load() = AppSettings(apiKey = "fixture", autoSpeak = true, voice = "stella")
        }
        val events = mutableListOf<NativeEvent>()
        val controller = SpeechController(settings,
            ReplyStreamer(TtsSynthesizer(gateway, cache), output, scope, diagnosticLog = { null }), cache,
            object : EventSink { override fun emit(event: NativeEvent) { events += event } })
        try {
            controller.speak("same-line", "第一遍。")
            output.starts.getValue(1)()
            assertEquals("same-line", controller.playingId)
            controller.speak("same-line", "第二遍。")
            output.starts.getValue(2)()
            assertEquals("same-line", controller.playingId)

            output.dones.getValue(1)()
            assertEquals("同一行重新朗读后，旧的完成回调不能清除新的播放身份",
                "same-line", controller.playingId)
            output.starts.getValue(1)()
            assertEquals("同一行重新朗读后，旧的开始回调不能改写新的播放身份",
                "same-line", controller.playingId)

            output.dones.getValue(2)()
            assertNull(controller.playingId)
            assertEquals(1, events.count { it is NativeEvent.TtsDone })
            assertTrue(events.filterIsInstance<NativeEvent.TtsStart>().all { it.id == "same-line" })
        } finally {
            controller.dispose()
            scope.cancel()
        }
    }
}
