package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.platform.android.voice.PushToTalkSession
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.platform.android.audio.WavRecorder
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.WavCapture
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PushToTalkDiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Capture : WavCapture {
        val bytes = ByteArray(2048) { (it % 251).toByte() }
        var recording = false
        var released = true
        private val listeners = mutableListOf<() -> Unit>()
        override fun access() = MicrophoneAccess.AVAILABLE
        override fun isRecording() = recording
        override fun resourceReleased() = released
        override fun capturedAudio() = bytes.copyOf()
        override fun onResourceReleased(observer: () -> Unit): AutoCloseable { listeners += observer; return AutoCloseable { listeners -= observer } }
        override fun startRecording(onFailure: (String) -> Unit): Boolean { recording=true;released=false;return true }
        override fun stopRecording(): ByteArray { recording=false;release();return bytes.copyOf() }
        override fun cancelRecording() { recording=false }
        fun release() { released=true;listeners.toList().also { listeners.clear() }.forEach { it() } }
    }
    private fun rows(log: DiagnosticLog): List<Pair<JSONObject,JSONObject>> = log.traceIds().flatMap { id ->
        log.readTrace(id).let { events -> (0 until events.length()).map { index -> events.getJSONObject(index).let {
            it to JSONObject(log.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        } } }
    }
    private fun settings() = TestSettingsGateway(AppSettings(apiKey="voice-private-test-key"))
    private fun audio(transcribe: () -> String) = object : AudioGateway {
        override fun transcribe(apiKey: String,wav: ByteArray)=transcribe()
        override fun synthesize(apiKey: String,text: String,voice: String): ByteArray=error("unused")
    }
    @Test fun cancelledRecordingRetainsBytesAndWaitsForActualResourceRelease() {
        val log=DiagnosticLog(temporary.newFolder())
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val capture=Capture()
        val session=PushToTalkSession(settings(),audio { error("Cancelled input must not transcribe") },capture,{_,_,_,_->},
            TestEventSink(),scope,diagnosticLog={log})
        try {
            assertTrue(session.start("cancelled-input")); session.cancel()
            var events=rows(log)
            assertTrue(events.any { it.first.getString("eventType")=="cancellation.requested" })
            assertFalse(events.any { it.first.getString("eventType") in setOf("device.released","cancellation.observed") })
            val audio=events.single { it.first.getString("eventType")=="capture.audio.persisted" }.second.getJSONObject("evidence")
            assertArrayEquals(capture.bytes,log.readEvidence(audio))
            capture.release(); events=rows(log)
            assertEquals(1,events.count { it.first.getString("eventType")=="device.released" })
            assertEquals(1,events.count { it.first.getString("eventType")=="cancellation.observed" })
            assertTrue(events.any { it.first.getJSONObject("businessRefs").optString("submissionId")=="cancelled-input" })
        } finally { session.dispose();scope.cancel();log.close() }
    }
    @Test fun aNormalReleaseTranscribesAndPublishesExactlyOnce() {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val capture=Capture()
        var transcriptions=0
        val published=java.util.concurrent.CopyOnWriteArrayList<NativeEvent>()
        val session=PushToTalkSession(settings(),audio { transcriptions++; "你好" },capture,{_,_,_,_->},
            TestEventSink(published),scope,diagnosticLog={null})
        try {
            assertTrue(session.start("ptt-normal"))
            session.stopAndTranscribe("ptt-normal")
            runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            assertEquals(1,transcriptions)
            assertEquals(1,published.filterIsInstance<NativeEvent.AsrResult>().count { it.ok })
        } finally { session.dispose();scope.cancel() }
    }

    @Test fun pcmLimitCancelsTheSameTakeWithoutSubmittingPartialAudio() {
        var active = false
        lateinit var feed: (ShortArray) -> Unit
        val input = object : PcmInput {
            override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
            override fun isRunning() = active
            override fun start(route: PcmInput.Route,
                               onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
                feed = onFrame
                active = true
                return true
            }
            override fun requestStop() { active = false }
            override fun stop() = requestStop()
            override fun cancel() = requestStop()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val events = mutableListOf<NativeEvent>()
        val recorder = WavRecorder(input, maxBytes = 2048)
        val session = PushToTalkSession(settings(), audio { error("PV14 cannot transcribe") }, recorder,
            { _, _, _, _ -> }, TestEventSink(events), scope, diagnosticLog = { null })
        try {
            assertTrue(session.start("bounded"))
            feed(ShortArray(1024) { 1 })
            assertTrue(active)
            val stale = feed
            feed(shortArrayOf(2))
            session.stopAndTranscribe("bounded")
            assertFalse("pet-voice.md PV14 microphone must be released", active)
            assertFalse(session.isActive())
            assertNull(recorder.capturedAudio())
            assertEquals("bounded", events.filterIsInstance<NativeEvent.Error>().single().id)
            assertTrue(session.start("next"))
            stale(ShortArray(1025))
            session.cancel("bounded")
            assertTrue(active)
            assertTrue(events.none { it is NativeEvent.AsrResult })
        } finally {
            session.dispose()
            scope.cancel()
        }
    }

    @Test fun releasingAfterASystemInterruptionTranscribesAndSubmitsNothing() {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val capture=Capture()
        var transcriptions=0
        val published=java.util.concurrent.CopyOnWriteArrayList<NativeEvent>()
        val session=PushToTalkSession(settings(),audio { transcriptions++; "should not be used" },capture,{_,_,_,_->},
            TestEventSink(published),scope,diagnosticLog={null})
        try {
            assertTrue(session.start("ptt-interrupted"))
            session.interruptFromSystem("音频被系统打断")
            session.stopAndTranscribe("ptt-interrupted")
            runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            assertEquals("an interrupted take is not transcribed",0,transcriptions)
            assertEquals("an interrupted release is not submitted",0,published.filterIsInstance<NativeEvent.AsrResult>().count { it.ok })
        } finally { session.dispose();scope.cancel() }
    }

    @Test fun lateTranscriptionIsRetainedWithoutPublishingAnAbandonedInput() {
        val log=DiagnosticLog(temporary.newFolder())
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val capture=Capture()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val published=java.util.concurrent.CopyOnWriteArrayList<NativeEvent>()
        val session=PushToTalkSession(settings(),audio { entered.countDown();check(release.await(5,TimeUnit.SECONDS));"late sentence voice-private-test-key" },
            capture,{_,_,_,_->},TestEventSink(published),scope,diagnosticLog={log})
        try {
            assertTrue(session.start("late-input"));session.stopAndTranscribe("late-input")
            assertTrue(entered.await(5,TimeUnit.SECONDS));session.cancel();release.countDown()
            runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            assertFalse(published.any { it is NativeEvent.AsrResult && it.ok })
            val retained=rows(log).single { it.first.getString("eventType")=="capture.transcription" }.second
            assertFalse(retained.getBoolean("acceptedByCurrentTake"))
            assertTrue(retained.getString("raw").contains("late sentence"))
            assertFalse(retained.toString().contains("voice-private-test-key"))
        } finally { release.countDown();session.dispose();scope.cancel();log.close() }
    }
}
