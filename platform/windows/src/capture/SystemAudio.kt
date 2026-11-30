package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.hardware.audio.SpeechOutput
import com.mindtravel.reduction.feature.voice.SpeechPlaybackFacts
import com.mindtravel.reduction.feature.voice.SpeechPlaybackFact
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The computer's own loudspeakers and microphone, reached through the PulseAudio client
 * tool `pacat`: one process that plays whatever PCM it is fed, and one, while recording,
 * that hands back what the microphone hears. No browser is involved in either.
 */
class SystemAudio private constructor(private val pacat: File?, private val libraries: String) {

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
            val out = line ?: start(listOf("--playback", "--rate=$PLAY_RATE", "--latency-msec=80")).let { process ->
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

    internal fun openCapture(input: String? = null): CaptureRecording = ProcessCaptureRecording(
        start(listOf("--record", "--rate=$RECORD_RATE", "--latency-msec=20", "--process-time-msec=10"), input))

    private fun start(mode: List<String>, input: String? = null): Process {
        if (pacat == null) {
            val java = File(System.getProperty("java.home"), "bin/java.exe")
            val command = listOf(java.path, "-cp", System.getProperty("java.class.path"),
                WindowsPcm::class.java.name, if ("--record" in mode) "record" else "play")
            return ProcessBuilder(command + listOfNotNull(input))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        }
        val command = listOf(pacat.path) + mode + listOf("--raw", "--format=s16le", "--channels=1", "--client-name=Reduction")
        return ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
            if (libraries.isNotEmpty()) environment()["LD_LIBRARY_PATH"] = libraries
        }.start()
    }

    companion object {
        const val PLAY_RATE = 24_000
        const val RECORD_RATE = 16_000

        /** What the sound system holds back before a sample reaches the loudspeaker. */
        private const val OUTPUT_LAG_MS = 150L
        private const val AHEAD_MS = 4_000L

        /**
         * The audio tool, where there is one: the system's own, or the copy `platform/windows/install.sh`
         * installs in the tools directory. Null when the sound system cannot be reached — then the page
         * in the browser has to do the sounding and listening.
         */
        fun find(): SystemAudio? {
            if (DesktopRuntime.windows) return SystemAudio(null, "")
            val own = DesktopRuntime.toolDirectory("REDUCTION_AUDIO_DIR","audio")
            val bundled = File(own, "usr/bin/pacat")
            val lib = File(own, "usr/lib/x86_64-linux-gnu")
            val candidates = listOf(bundled to "${lib.path}:${lib.path}/pulseaudio") +
                System.getenv("PATH").orEmpty().split(':').map { File(it, "pacat") to "" }
            for ((tool, libraries) in candidates) {
                if (!tool.canExecute()) continue
                val audio = SystemAudio(tool, libraries)
                // A tool that cannot reach the sound server leaves at once.
                val probe = runCatching { audio.start(listOf("--playback", "--rate=$PLAY_RATE")) }.getOrNull() ?: continue
                Thread.sleep(400)
                val alive = probe.isAlive
                probe.destroyForcibly()
                if (alive) return audio
            }
            return null
        }
    }
}
