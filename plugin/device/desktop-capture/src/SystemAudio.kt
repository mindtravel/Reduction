package com.mindtravel.reduction.plugin.device.desktopcapture

import com.mindtravel.reduction.runtime.platform.DesktopAudio
import com.mindtravel.reduction.runtime.platform.PcmAudioProcesses

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.process.ChildProcesses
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

    private val writer = Any()
    private var player: Process? = null
    private var line: OutputStream? = null
    private var stopping: Process? = null

    /** When everything handed over so far will have been heard, on the system clock. */
    private var heardBy = 0L

    /** Plays [pcm] (24 kHz mono, 16 bit) after whatever is already sounding. */
    fun play(pcm: ByteArray) { play(pcm) { true } }

    internal fun play(pcm: ByteArray, active: () -> Boolean): Boolean {
        if (pcm.isEmpty()) return true
        synchronized(writer) {
            try {
                val out = synchronized(this) {
                    line ?: run {
                        if (!active()) return false
                        ChildProcesses.register(playback()).let { process ->
                            player = process
                            process.outputStream.also { line = it }
                        }
                    }
                }
                out.write(pcm)
                out.flush()
                synchronized(this) { heardBy = maxOf(System.currentTimeMillis(), heardBy) + pcm.size / 2 * 1000L / PLAY_RATE }
                return true
            } catch (t: Throwable) {
                Logs.add("Speaker failed: ${t.message}")
                silence()
                return active()
            }
        }
    }

    /** How long until what has been handed over has been heard. */
    fun remainingMillis(): Long = synchronized(this) { (heardBy - System.currentTimeMillis()).coerceAtLeast(0) + OUTPUT_LAG_MS }

    /** Stops the sound at once and waits at most [FORCE_WAIT_MS] for the playback process to exit. */
    fun silence(): Boolean = stopPlayback(FORCE_WAIT_MS)

    /** Ends the recorded playback process handle; true only when its exit is confirmed. */
    fun forceSilence(timeoutMs: Long = FORCE_WAIT_MS): Boolean = stopPlayback(timeoutMs)

    private fun stopPlayback(timeoutMs: Long): Boolean {
        val process: Process?
        val out: OutputStream?
        synchronized(this) {
            process = player
            out = line
            player = null
            line = null
            heardBy = 0
            if (process != null) stopping = process
        }
        if (process != null) {
            process.destroyForcibly()
            runCatching { out?.close() }
        }
        val target = process ?: synchronized(this) { stopping }
        if (target == null) return true
        if (!target.isAlive) { clearStopping(target); return true }
        target.destroyForcibly()
        val exited = try {
            target.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return !target.isAlive
        }
        val stopped = exited || !target.isAlive
        if (stopped) clearStopping(target)
        return stopped
    }

    private fun clearStopping(process: Process) {
        synchronized(this) { if (stopping === process) stopping = null }
    }

    /** Speech for the conversation: pieces in order, with word of when they start and end. */
    inner class Speech(private val onMain: (() -> Unit) -> Unit) : SpeechOutput, SpeechPlaybackFacts {
        @Volatile private var session = 0L
        private var started = false
        private var onStart: () -> Unit = {}
        private var onDone: () -> Unit = {}
        private var ending: ScheduledFuture<*>? = null
        private var observer: ((SpeechPlaybackFact) -> Unit)? = null
        override fun observePlayback(token: Long, observer: (SpeechPlaybackFact) -> Unit) {
            synchronized(this) { if(token==session)this.observer=observer }
        }

        override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
            stop()
            return synchronized(this) {
                val current = ++session
                started = false
                this.onStart = onStart
                this.onDone = onDone
                current
            }
        }

        override suspend fun send(pcm: ByteArray, token: Long): Boolean {
            // Not too far ahead of the ear: what is queued cannot be taken back piece by piece.
            while (remainingMillis() > AHEAD_MS) {
                kotlinx.coroutines.delay(100)
                if (synchronized(this) { session } != token) return false
            }
            if (!play(pcm) { session == token }) return false
            val actual = synchronized(this@SystemAudio) { player }
            synchronized(this) {
                if (session != token) return false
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

        override fun finish(token: Long) {
            synchronized(this) {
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
        }

        override fun stop() {
            val observation: ((SpeechPlaybackFact) -> Unit)?
            synchronized(this) {
                observation=observer
                observer=null
                session++
                ending?.cancel(false)
                ending = null
            }
            val actual=synchronized(this@SystemAudio) { player }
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
        ChildProcesses.register(recording(input)), onBytes)

    /** Stops playback and its scheduler; remaining child handles are still tracked by the process registry. */
    fun close() {
        silence()
        timer.shutdownNow()
    }

    companion object {
        const val PLAY_RATE = PcmAudioProcesses.PLAY_RATE
        const val RECORD_RATE = PcmAudioProcesses.RECORD_RATE

        /** How long the sound system holds back before a sample reaches the loudspeaker. */
        private const val OUTPUT_LAG_MS = 150L
        private const val AHEAD_MS = 4_000L
        private const val FORCE_WAIT_MS = 1_000L

        /** This machine's loudspeaker and microphone as [platform] reaches them, or null without sound. */
        fun find(platform: DesktopAudio): SystemAudio? = platform.systemAudio()?.let { SystemAudio(it.playback, it.recording) }
    }
}
