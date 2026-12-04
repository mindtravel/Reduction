package com.mindtravel.reduction.runtime.api.audio

enum class MicrophoneAccess { AVAILABLE, PERMISSION_REQUIRED, UNAVAILABLE }

/** One host-supplied microphone session producing 16 kHz mono PCM. */
interface PcmInput {
    enum class Route { DEFAULT, BUILT_IN, RECOGNITION, COMMUNICATION }

    fun access(route: Route): MicrophoneAccess
    fun isRunning(): Boolean
    /** Observation of this owner's resource release; null when the host cannot prove it. Shared hardware may serve another owner. */
    fun resourceReleased(): Boolean? = null
    fun onResourceReleased(observer: () -> Unit): AutoCloseable {
        if (resourceReleased() == true) observer()
        return AutoCloseable {}
    }
    fun start(route: Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean
    fun requestStop()
    fun stop()
    fun cancel()

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}

/** One push-to-talk microphone session, with an optional notification for a failure after start. */
interface WavCapture {
    fun access(): MicrophoneAccess
    fun isRecording(): Boolean
    fun resourceReleased(): Boolean? = null
    fun onResourceReleased(observer: () -> Unit): AutoCloseable {
        if (resourceReleased() == true) observer()
        return AutoCloseable {}
    }
    /** Full bytes observed for the most recently ended capture, including cancelled or silent input. */
    fun capturedAudio(): ByteArray? = null
    fun startRecording(onFailure: (String) -> Unit = {}): Boolean
    fun stopRecording(): ByteArray?
    fun cancelRecording()
}
