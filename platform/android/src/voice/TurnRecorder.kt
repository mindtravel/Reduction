package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.platform.android.audio.PcmBuffer
import com.mindtravel.reduction.platform.android.model.voice.VoiceDetector
import com.mindtravel.reduction.platform.android.model.wake.KeywordSpotterModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Records one spoken turn.
 *
 * The microphone is warmed up ahead of time — opened, with its audio thrown away — so
 * that [start] begins recording on the very next frame instead of waiting for the
 * device. From then on everything is kept, and each frame is judged on the device: is
 * someone speaking, was the end word said, is the turn over.
 */
class TurnRecorder(
    private val capture: PcmInput,
    private val voice: VoiceDetector,
    private val endWordSpotter: KeywordSpotterModel,
    private val onCaptureBound: (String, String) -> Unit = { _, _ -> },
    private val diagnosticLog: () -> DiagnosticLog? = { DiagnosticLog.current }
) {
    class Stopped internal constructor(
        val wav: ByteArray?,
        val speech: Boolean,
        private val diagnostics: VoiceDiagnostics?,
        private val released: Boolean
    ) {
        fun persistEvidence() {
            if (wav != null) diagnostics?.audio(wav)
            diagnostics?.released(released, "pcm.stop_returned_and_resource_owner_released")
        }
    }
    private class Turn(
        val onSpeechStart: () -> Unit,
        val onAlive: () -> Unit,
        val onEnd: (reason: String) -> Unit,
        val onTimeout: () -> Unit,
        val onError: (String) -> Unit,
        val spotting: Boolean
    ) {
        var frames = 0
        var over = false
    }

    private val pcm = PcmBuffer()
    private val endpointer = TurnEndpointer()

    /** The turn being recorded. Null while warming up: frames are discarded. */
    @Volatile
    private var turn: Turn? = null

    @Volatile
    private var speechStarted = false
    private var spotting = false
    private var loudest = 0
    private var warmedAt = 0L
    private var firstAudio = CountDownLatch(1)
    @Volatile private var diagnostics: VoiceDiagnostics? = null
    internal fun diagnosticContext() = diagnostics?.context

    /**
     * Opens the microphone without recording yet and gets the detectors ready.
     * Safe to call when already warm.
     */
    @Synchronized
    fun warmUp(useCommunicationSource: Boolean): Boolean {
        if (capture.isRunning()) return true
        val observed = VoiceDiagnostics("android.turn-recorder", diagnosticLog()).also { diagnostics=it }
        turn = null
        voice.reset()
        spotting = try {
            endWordSpotter.open(END_WORDS)
            true
        } catch (t: Throwable) {
            Logs.add("End word spotter unavailable: ${t.message}")
            false
        }
        firstAudio = CountDownLatch(1)
        warmedAt = System.currentTimeMillis()
        val arrived = firstAudio
        val started = capture.start(
            route = if (useCommunicationSource) PcmInput.Route.COMMUNICATION else PcmInput.Route.RECOGNITION,
            onFrame = { frame ->
                if (arrived.count > 0) {
                    Logs.add("Microphone: first audio ${System.currentTimeMillis() - warmedAt}ms after opening")
                    arrived.countDown()
                    observed.ready("pcm.first_audio_frame")
                }
                turn?.let { record(it, frame) }
            },
            onFailure = { message ->
                observed.failed(message,capture.resourceReleased() == true)
                val current = turn
                if (current != null && !current.over) current.onError(message) else Logs.add("Microphone error: $message")
            }
        )
        if (!started) { Logs.add("Microphone could not be opened"); observed.failed("microphone_open_failed",capture.resourceReleased() == true) }
        else capture.onResourceReleased { observed.released(true,"pcm.resource_release_callback") }
        return started
    }

    /** Waits until the microphone has delivered audio. False when it has not within [timeoutMs]. */
    fun awaitAudio(timeoutMs: Long): Boolean = firstAudio.await(timeoutMs, TimeUnit.MILLISECONDS)

    /** Starts recording a turn with the next frame. Warms up first if that has not been done. */
    fun start(
        onSpeechStart: () -> Unit,
        onAlive: () -> Unit,
        /** The turn ended by itself: the end word was heard. */
        onEnd: (reason: String) -> Unit,
        /** Nobody spoke. */
        onTimeout: () -> Unit,
        onError: (String) -> Unit,
        session: String = ""
    ): Boolean {
        val warm = capture.isRunning()
        if (!warm && !warmUp(useCommunicationSource = false)) {
            onError("无法启动录音")
            return false
        }
        speechStarted = false
        diagnostics?.bind(session)
        if (session.isNotBlank()) diagnostics?.traceId?.takeIf(String::isNotBlank)?.let { onCaptureBound(session, it) }
        loudest = 0
        synchronized(pcm) { pcm.reset() }
        endpointer.reset(System.currentTimeMillis())
        Logs.add("Turn recording start warm=$warm endWordSpotter=$spotting")
        turn = Turn(onSpeechStart, onAlive, onEnd, onTimeout, onError, spotting)
        return true
    }

    /**
     * The audio so far, once someone has spoken — for the live caption, which is asked for
     * every second. A turn can run for minutes, so only its last [CAPTION_TAIL_BYTES] are
     * handed over: the caption needs what is being said now, and re-sending the whole
     * recording every second would grow with the turn. The whole recording is kept for the
     * final transcript.
     */
    fun snapshotWav(): ByteArray? {
        if (!speechStarted) return null
        return synchronized(pcm) {
            val until = pcm.size()
            if (until == 0) return null
            val from = maxOf(0, until - CAPTION_TAIL_BYTES)
            pcm.encodeRange(WavEncoder.SAMPLE_RATE, 1, from, until)
        }
    }

    /** Stops capture and returns its recording and evidence input; evidence persistence stays explicit. */
    fun stop(): Stopped {
        turn = null
        capture.stop()
        endWordSpotter.close()
        val wav = synchronized(pcm) {
            val bytes = pcm.size()
            if (bytes == 0) null else pcm.encodeRange(WavEncoder.SAMPLE_RATE, 1, 0, bytes)
        }
        val released = capture.resourceReleased() == true
        val speech = speechStarted
        speechStarted = false
        return Stopped(wav, speech, diagnostics, released)
    }

    fun cancel() {
        diagnostics?.cancelRequested()
        turn = null
        capture.cancel()
        endWordSpotter.close()
        val wav = synchronized(pcm) {
            val bytes = pcm.size()
            if (bytes == 0) null else pcm.encodeRange(WavEncoder.SAMPLE_RATE, 1, 0, bytes)
        }
        if (wav != null) diagnostics?.audio(wav)
        diagnostics?.released(capture.resourceReleased() == true,"pcm.cancel_returned_and_resource_owner_released")
        synchronized(pcm) { pcm.reset() }
        speechStarted = false
    }

    /** Runs on the capture thread, once per 100 ms frame. */
    private fun record(turn: Turn, frame: ShortArray) {
        if (turn.over) return
        writeFrame(frame)
        // Frames arriving is the proof that recording is alive.
        if (turn.frames++ % ALIVE_EVERY_FRAMES == 0) turn.onAlive()

        val speech = voice.isSpeech(frame)
        val endWord = turn.spotting && endWordSpotter.accept(frame, PcmInput.SAMPLE_RATE) != null
        when (endpointer.onFrame(speech, endWord, System.currentTimeMillis())) {
            TurnEndpointer.Decision.CONTINUE -> Unit
            TurnEndpointer.Decision.SPEECH_STARTED -> {
                speechStarted = true
                Logs.add("Turn: speech started")
                turn.onSpeechStart()
            }
            TurnEndpointer.Decision.NO_SPEECH -> {
                turn.over = true
                val note = "nobody spoke; loudest sample $loudest of 32768"
                Logs.add("Turn: $note")
                capture.requestStop()
                turn.onTimeout()
            }
            TurnEndpointer.Decision.END_BY_WORD -> {
                turn.over = true
                Logs.add("Turn: end word heard")
                turn.onEnd("end word")
            }
        }
    }

    private fun writeFrame(frame: ShortArray) {
        synchronized(pcm) {
            for (sample in frame) {
                val value = sample.toInt()
                if (value > loudest || -value > loudest) loudest = if (value < 0) -value else value
                pcm.write(value and 0xff)
                pcm.write((value shr 8) and 0xff)
            }
        }
    }

    private companion object {
        /** Frames are 100 ms: an alive signal with the first frame, then twice a second. */
        const val ALIVE_EVERY_FRAMES = 5

        /** How much of a recording the live caption is given: the last 15 seconds, 480 KB at 16 kHz. */
        const val CAPTION_TAIL_BYTES = 15 * WavEncoder.SAMPLE_RATE * 2

        /** Keyword spotter syntax: the syllables of "完毕". */
        const val END_WORDS = "w án b ì @完毕"
    }
}
