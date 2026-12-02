package com.mindtravel.reduction.platform.android.feature.update.ui

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.WavCapture
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.platform.android.voice.PushToTalkSession
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PushToTalkUpdateSafetyTest {
    @Test fun theRealRecordingSessionStaysBusyThroughTranscriptionAndSaving() {
        val transcribing = CountDownLatch(1)
        val releaseTranscription = CountDownLatch(1)
        val saving = CountDownLatch(1)
        val releaseSaving = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var microphone = false
        val session = PushToTalkSession(object : SettingsGateway { override fun load() = AppSettings(apiKey = "fixture") },
            object : AudioGateway {
                override fun transcribe(apiKey: String, wav: ByteArray): String {
                    transcribing.countDown(); check(releaseTranscription.await(5, TimeUnit.SECONDS)); return "保留这次输入"
                }
                override fun synthesize(apiKey: String, text: String, voice: String): ByteArray = error("No speech synthesis")
            }, object : WavCapture {
                override fun access() = MicrophoneAccess.AVAILABLE
                override fun isRecording() = microphone
                override fun startRecording(onFailure: (String) -> Unit): Boolean { microphone = true; return true }
                override fun stopRecording(): ByteArray { microphone = false; return ByteArray(2048) }
                override fun cancelRecording() { microphone = false }
            }, { _, _, _, _ -> saving.countDown(); check(releaseSaving.await(5, TimeUnit.SECONDS)) },
            object : EventSink { override fun emit(event: NativeEvent) {} }, scope)
        try {
            assertFalse(session.isActive())
            assertTrue(session.start("update-safety"))
            assertTrue(session.isActive())
            session.stopAndTranscribe("update-safety")
            assertTrue(transcribing.await(5, TimeUnit.SECONDS))
            assertFalse(microphone)
            assertTrue("The updater must protect ASR after the microphone closes", session.isActive())
            releaseTranscription.countDown()
            assertTrue(saving.await(5, TimeUnit.SECONDS))
            assertTrue("The original recording must finish saving before installation", session.isActive())
            releaseSaving.countDown()
            runBlocking { withTimeout(5_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            assertFalse(session.isActive())
        } finally {
            releaseTranscription.countDown(); releaseSaving.countDown(); session.dispose(); scope.cancel()
        }
    }
}
