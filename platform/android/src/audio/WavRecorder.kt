package com.mindtravel.reduction.platform.android.audio

import com.mindtravel.reduction.data.files.media.WavEncoder

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.api.audio.WavCapture
import java.io.ByteArrayOutputStream

/** One growable PCM buffer whose used range can be encoded without copying it out first. */
internal class PcmBuffer : ByteArrayOutputStream() {
    fun encodeRange(rate: Int, channels: Int, from: Int, until: Int): ByteArray {
        require(until <= size()) { "PCM range exceeds written audio" }
        return WavEncoder.encodeRange(buf, rate, channels, from, until)
    }
}

class WavRecorder(private val capture: PcmInput, private val maxBytes: Int = 64 * 1024 * 1024,
                  private val sessions: AndroidAudioSessionCoordinator? = null) : WavCapture {
    private val pcm = PcmBuffer()

    @Volatile
    private var recording = false
    private var generation = 0L
    private var overflow = false

    private var peak = 0
    @Volatile private var completedAudio: ByteArray? = null

    override fun access() = capture.access(PcmInput.Route.BUILT_IN)

    override fun startRecording(onFailure: (String) -> Unit): Boolean {
        if (recording) return true
        val take = synchronized(pcm) {
            pcm.reset()
            peak = 0
            overflow = false
            ++generation
        }
        completedAudio = null
        val handoff = sessions?.let { it.beginManualInput() ?: return false }
        recording = true
        var started = false
        try {
            started = startCapture(take, onFailure)
            if (started && handoff != null) capture.onResourceReleased { handoff.close() }
            return started
        } finally {
            if (!started) {
                recording = false
                handoff?.close()
            }
        }
    }

    private fun startCapture(take: Long, onFailure: (String) -> Unit): Boolean =
        capture.start(
            route = PcmInput.Route.BUILT_IN,
            onFrame = { frame ->
                val exceeded = synchronized(pcm) {
                    if (!recording || generation != take || overflow) return@synchronized false
                    if (frame.size <= (maxBytes - pcm.size()) / 2) {
                        writeShortArray(pcm, frame)
                        false
                    } else {
                        overflow = true
                        pcm.reset()
                        peak = 0
                        true
                    }
                }
                // The session owner checks the take before cancelling its microphone.
                if (exceeded) onFailure("录音超过内存上限，已停止，请分段录制")
            },
            onFailure = { message ->
                synchronized(pcm) {
                    if (!recording || generation != take || overflow) return@start
                    recording = false
                    completedAudio = encodeCurrent()
                }
                Logs.add("Record error: $message")
                onFailure(message)
            }
        )

    override fun stopRecording(): ByteArray? {
        if (!recording && !capture.isRunning()) return null
        recording = false
        capture.stop()
        return synchronized(pcm) {
            logSignal("stopped")
            completedAudio = encodeCurrent()
            val captured = completedAudio.takeIf { peak > 0 }
            pcm.reset()
            peak = 0
            captured
        }
    }

    override fun cancelRecording() {
        recording = false
        capture.cancel()
        synchronized(pcm) {
            logSignal("cancelled")
            completedAudio = encodeCurrent()
            pcm.reset(); peak = 0
        }
    }

    override fun isRecording(): Boolean = recording
    override fun resourceReleased(): Boolean? = capture.resourceReleased()
    override fun onResourceReleased(observer: () -> Unit): AutoCloseable = capture.onResourceReleased(observer)
    override fun capturedAudio(): ByteArray? = completedAudio?.copyOf()

    private fun encodeCurrent(): ByteArray? {
        val bytes = pcm.size()
        return if (bytes == 0) null else pcm.encodeRange(WavEncoder.SAMPLE_RATE, 1, 0, bytes)
    }

    private fun logSignal(outcome:String) {
        if(pcm.size()==0)return
        val signal="Microphone $outcome: samples=${pcm.size()/2}, peak=$peak"
        Logs.add(signal)
        if(com.mindtravel.reduction.BuildConfig.DEBUG)runCatching { android.util.Log.d("ReductionAudio",signal) }
    }

    private fun writeShortArray(out: ByteArrayOutputStream, frame: ShortArray) {
        for (sample in frame) {
            val value = sample.toInt()
            peak = maxOf(peak,kotlin.math.abs(value))
            out.write(value and 0xff)
            out.write((value shr 8) and 0xff)
        }
    }
}
