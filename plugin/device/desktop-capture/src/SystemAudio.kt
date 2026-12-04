package com.mindtravel.reduction.plugin.device.desktopcapture

import com.mindtravel.reduction.runtime.platform.DesktopAudio
import com.mindtravel.reduction.runtime.platform.PcmAudioProcesses

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFacts
import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact
import org.json.JSONObject
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Streams PCM through processes provided by the desktop's audio capability. */
class SystemAudio(private val playback: () -> Process, private val recording: (String?) -> Process) {

    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "reduction-audio").apply { isDaemon = true } }

    // ── playing ─────────────────────────────────────────────────────────────

    private var player: Process? = null
    private var line: OutputStream? = null

    /** When everything handed over so far will have been heard, on the system clock. */
    private var heardBy = 0L

    /** Plays [pcm] (24 kHz mono, 16 bit) after whatever is already sounding. */
    @Synchronized
    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        try {
            val out = line ?: playback().let { process ->
                player = process
                process.outputStream.also { line = it }
            }
            out.write(pcm)
            out.flush()
            heardBy = maxOf(System.currentTimeMillis(), heardBy) + pcm.size / 2 * 1000L / PLAY_RATE
        } catch (t: Throwable) {
            Logs.add("Speaker failed: ${t.message}")
            silence()
        }
    }

    /** How long until what has been handed over has been heard. */
    @Synchronized
    fun remainingMillis(): Long = (heardBy - System.currentTimeMillis()).coerceAtLeast(0) + OUTPUT_LAG_MS

    /** Stops the sound at once, dropping what has not been heard yet. */
    @Synchronized
    fun silence() {
        runCatching { line?.close() }
        player?.destroyForcibly()
        player = null
        line = null
        heardBy = 0
    }

    /** Speech for the conversation: pieces in order, with word of when they start and end. */
    inner class Speech(private val onMain: (() -> Unit) -> Unit) : SpeechOutput, SpeechPlaybackFacts {
        private var session = 0L
        private var started = false
        private var onStart: () -> Unit = {}
        private var onDone: () -> Unit = {}
        private var ending: ScheduledFuture<*>? = null
        private var observer: ((SpeechPlaybackFact) -> Unit)? = null
        @Synchronized override fun observePlayback(token: Long, observer: (SpeechPlaybackFact) -> Unit) {
            if(token==session)this.observer=observer
        }

        @Synchronized
        override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
            stop()
            val current = ++session
            started = false
            this.onStart = onStart
            this.onDone = onDone
            return current
        }

        override suspend fun send(pcm: ByteArray, token: Long): Boolean {
            // Not too far ahead of the ear: what is queued cannot be taken back piece by piece.
            while (remainingMillis() > AHEAD_MS) {
                kotlinx.coroutines.delay(100)
                if (synchronized(this) { session } != token) return false
            }
            synchronized(this) {
                if (session != token) return false
                play(pcm)
                val actual=synchronized(this@SystemAudio) { player }
                if(actual==null) observer?.invoke(SpeechPlaybackFact("failed",true,JSONObject().put("boundary","system_audio.play").put("processAvailable",false)))
                if (!started) {
                    started = true
                    val begin = onStart
                    observer?.invoke(SpeechPlaybackFact("bytes_written",actual!=null,JSONObject().put("boundary","system_audio.write_returned").put("processAvailable",actual!=null)))
                    onMain { begin() }
                }
            }
            return true
        }

        @Synchronized
        override fun finish(token: Long) {
            if (session != token) return
            val done = onDone
            ending = timer.schedule({
                if (synchronized(this) { session } == token) {
                    synchronized(this) { observer }?.invoke(SpeechPlaybackFact("completion_estimated",false,JSONObject()
                        .put("boundary","pcm_duration_timer").put("playbackHeadObserved",false)))
                    onMain { done() }
                }
            }, remainingMillis(), TimeUnit.MILLISECONDS)
        }

        @Synchronized
        override fun stop() {
            val observation=observer
            observer=null
            val actual=synchronized(this@SystemAudio) { player }
            session++
            ending?.cancel(false)
            ending = null
            silence()
            if(observation!=null) {
                if(actual==null) observation(SpeechPlaybackFact("stopped",true,JSONObject().put("boundary","system_audio.no_process")))
                else actual.onExit().thenAccept { ended -> observation(SpeechPlaybackFact("stopped",true,JSONObject()
                    .put("boundary","system_audio.process_exit").put("pid",ended.pid()).put("exitCode",ended.exitValue()))) }
            }
        }
    }

    // ── recording ───────────────────────────────────────────────────────────

    fun openCapture(input: String? = null, onBytes: ((ByteArray) -> Unit)? = null): CaptureRecording = ProcessCaptureRecording(
        recording(input), onBytes)

    companion object {
        const val PLAY_RATE = PcmAudioProcesses.PLAY_RATE
        const val RECORD_RATE = PcmAudioProcesses.RECORD_RATE

        /** What the sound system holds back before a sample reaches the loudspeaker. */
        private const val OUTPUT_LAG_MS = 150L
        private const val AHEAD_MS = 4_000L

        /** This machine's loudspeaker and microphone as [platform] reaches them, or null without sound. */
        fun find(platform: DesktopAudio): SystemAudio? = platform.systemAudio()?.let { SystemAudio(it.playback, it.recording) }
    }
}
