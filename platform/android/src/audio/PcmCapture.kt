package com.mindtravel.reduction.hardware.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.core.audio.MicrophoneAccess
import com.mindtravel.reduction.core.audio.PcmInput
import com.mindtravel.reduction.core.audio.PcmInput.Route

internal class PcmCapture(private val context: Context, private val allowShared: Boolean = true,
                          private val selectedDevice: (() -> AudioDeviceInfo?)? = null) : PcmInput {
    @Volatile private var shared = false

    companion object {
        private const val SAMPLE_RATE = PcmInput.SAMPLE_RATE
        private const val FRAME_SAMPLES = SAMPLE_RATE / 10
    }

    @Volatile
    private var record: AudioRecord? = null

    @Volatile
    private var staff: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var generation = 0
    private val resourceWorkers = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var releaseFailed = false
    private val releaseObservers = linkedSetOf<() -> Unit>()
    override fun onResourceReleased(observer: () -> Unit): AutoCloseable {
        synchronized(releaseObservers) { releaseObservers += observer }
        notifyReleased()
        return AutoCloseable { synchronized(releaseObservers) { releaseObservers -= observer } }
    }
    private fun notifyReleased() {
        val ready = synchronized(releaseObservers) {
            if (resourceReleased()) releaseObservers.toList().also { releaseObservers.clear() } else emptyList()
        }
        ready.forEach { runCatching(it) }
    }

    private fun builtInInput(): AudioDeviceInfo? = context.getSystemService(AudioManager::class.java)
        ?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    override fun access(route: Route): MicrophoneAccess = when {
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
            MicrophoneAccess.PERMISSION_REQUIRED
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) ||
            (selectedDevice != null && selectedDevice.invoke() == null) ||
            (selectedDevice == null && route == Route.BUILT_IN && builtInInput() == null) -> MicrophoneAccess.UNAVAILABLE
        else -> MicrophoneAccess.AVAILABLE
    }

    override fun isRunning(): Boolean = running
    override fun resourceReleased(): Boolean = !running && !shared && resourceWorkers.get() == 0 && record == null && !releaseFailed

    override fun start(route: Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
        if (running || staff?.isAlive == true) return false
        if (access(route) != MicrophoneAccess.AVAILABLE) return false
        val preferredInput = if (selectedDevice != null) selectedDevice.invoke() ?: return false
            else if (route == Route.BUILT_IN) builtInInput() ?: return false else null
        val source = when (route) {
            Route.RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            Route.COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else -> MediaRecorder.AudioSource.MIC
        }
        val current = ++generation
        releaseFailed = false
        if (preferredInput == null && allowShared && WarmHeadsetInput.available) {
            running = true
            shared = true
            if (WarmHeadsetInput.attach(this, { frame ->
                if (running && current == generation) onFrame(frame)
            }, { message ->
                if (running && current == generation) {
                    running = false
                    shared = false
                    onFailure(message)
                }
            })) return true
            shared = false
        }
        running = true
        resourceWorkers.incrementAndGet()
        staff = Thread { loop(current, source, preferredInput, onFrame, onFailure) }
            .also { thread -> try { thread.start() } catch (failure: Throwable) { resourceWorkers.decrementAndGet(); throw failure } }
        return true
    }

    override fun requestStop() {
        running = false
        if (shared) {
            WarmHeadsetInput.detach(this)
            shared = false
            notifyReleased()
        }
    }

    override fun stop() {
        requestStop()
        if (Thread.currentThread() === staff) return
        record?.let { runCatching { it.stop() } }
        staff?.let { runCatching { it.join(1_500) } }
        staff = null
    }

    override fun cancel() {
        generation++
        requestStop()
        record?.let { runCatching { it.stop() } }
        if (Thread.currentThread() !== staff) {
            staff?.let { runCatching { it.join(1_500) } }
            staff = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop(
        current: Int,
        source: Int,
        preferredInput: AudioDeviceInfo?,
        onFrame: (ShortArray) -> Unit,
        onError: (String) -> Unit
    ) {
        var recorder: AudioRecord? = null
        var errorMessage: String? = null

        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            recorder = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, FRAME_SAMPLES * 4)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                errorMessage = "无法初始化麦克风"
            } else {
                record = recorder
                if (preferredInput != null && !recorder.setPreferredDevice(preferredInput)) {
                    error("Android 无法切换到所选麦克风")
                }
                recorder.startRecording()
                val buffer = ShortArray(FRAME_SAMPLES)
                var named = false
                while (running && current == generation) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (!running || current != generation) break
                    if (read <= 0) {
                        if (read < 0) {
                            if (running) errorMessage = "麦克风读取中断 ($read)"
                            break
                        }
                        continue
                    }
                    val actual = if (!named || preferredInput != null) recorder.routedDevice else null
                    if (!named) {
                        // Which microphone this really is: the log must be able to tell headset from phone.
                        named = true
                        Logs.add("Microphone input: requested=${preferredInput?.type} actual=${actual?.type} id=${actual?.id} ${actual?.productName ?: "unknown"}")
                    }
                    if (preferredInput != null && actual?.id != preferredInput.id) {
                        error("所选麦克风不可用或已断开（实际输入类型：${actual?.type ?: "未知"}）")
                    }
                    onFrame(buffer.copyOf(read))
                }
            }
        } catch (t: Throwable) {
            if (running && current == generation) {
                errorMessage = t.message ?: "录音失败"
                Logs.add("PCM capture error: $errorMessage")
            }
        } finally {
            if (record === recorder) record = null
            if (current == generation) running = false
            recorder?.let {
                runCatching { it.stop() }
                runCatching { it.release() }.onFailure { releaseFailed = true }
            }
            resourceWorkers.decrementAndGet()
            notifyReleased()
            if (Thread.currentThread() === staff) staff = null
        }

        if (errorMessage != null && current == generation) {
            onError(errorMessage)
        }
    }
}
