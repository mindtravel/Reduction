package com.mindtravel.reduction.platform.android.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.api.audio.PcmInput.Route
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Intent
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner
import java.util.concurrent.atomic.AtomicInteger

internal class PcmCapture(
    private val context: Context,
    private val allowShared: Boolean = true,
    private val selectedDevice: (() -> AudioDeviceInfo?)? = null,
    /** Which user intent owns this recorder. Wake is the only passive, resumable owner. */
    private val owner: Owner = Owner.TURN,
    /** The one process-wide coordinator, or null in isolated tests. */
    private val sessions: AndroidAudioSessionCoordinator? = null
) : PcmInput {
    @Volatile private var shared = false

    companion object {
        private const val SAMPLE_RATE = PcmInput.SAMPLE_RATE
        private const val FRAME_SAMPLES = SAMPLE_RATE / 10
        private val COUNTER = AtomicInteger()
    }

    @Volatile
    private var record: AudioRecord? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var generation = 0

    /** Set only for the non-shared path that owns a coordinator input lease. */
    @Volatile private var leaseRequestId: String? = null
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
        if (running || worker?.isAlive == true) return false
        if (access(route) != MicrophoneAccess.AVAILABLE) return false
        // A current RECORD_AUDIO grant is a live host fact, not a value captured at process start.
        sessions?.permissionAllowed = true
        val preferredInput = if (selectedDevice != null) selectedDevice.invoke() ?: return false
            else if (route == Route.BUILT_IN) builtInInput() ?: return false else null
        val source = when (route) {
            Route.RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            Route.COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else -> MediaRecorder.AudioSource.MIC
        }
        val current = COUNTER.incrementAndGet()
        generation = current
        releaseFailed = false
        if (preferredInput == null && allowShared && WarmHeadsetInput.available) {
            running = true
            shared = true
            leaseRequestId = null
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
        // The shared warm stream already owns the coordinator input lease. A direct
        // recorder is the resource, so it asks the same boundary before opening.
        val requestId = "capture-$current"
        val intent = Intent(owner, requestId, current.toLong(), route.name, resumable = owner == Owner.WAKE)
        if (sessions != null && !sessions.grantInput(intent)) {
            running = false
            return false
        }
        leaseRequestId = requestId
        running = true
        resourceWorkers.incrementAndGet()
        try {
            val thread = Thread { loop(current, requestId, source, preferredInput, onFrame, onFailure) }
            worker = thread
            thread.start()
        } catch (failure: Throwable) {
            running = false
            worker = null
            resourceWorkers.decrementAndGet()
            sessions?.finishInput(requestId, current.toLong())
            notifyReleased()
            throw failure
        }
        return true
    }

    override fun requestStop() {
        running = false
        if (shared) {
            WarmHeadsetInput.detach(this)
            shared = false
            notifyReleased()
        } else {
            leaseRequestId?.let { sessions?.cancelInput(it) }
        }
    }

    override fun stop() {
        requestStop()
        if (Thread.currentThread() === worker) return
        record?.let { runCatching { it.stop() } }
        worker?.let { runCatching { it.join(1_500) } }
        worker = null
    }

    override fun cancel() {
        requestStop()
        generation = 0
        record?.let { runCatching { it.stop() } }
        if (Thread.currentThread() !== worker) {
            worker?.let { runCatching { it.join(1_500) } }
            worker = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop(
        current: Int,
        requestId: String,
        source: Int,
        preferredInput: AudioDeviceInfo?,
        onFrame: (ShortArray) -> Unit,
        onError: (String) -> Unit
    ) {
        var recorder: AudioRecord? = null
        var errorMessage: String? = null
        var callback: AudioManager.AudioRecordingCallback? = null
        var routeListener: android.media.AudioRouting.OnRoutingChangedListener? = null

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
                    sessions?.inputRouteChanged(current.toLong(), lost = true)
                    error("Android 无法切换到所选麦克风")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // Registered before startRecording, as required for this recorder's policy silence.
                    val recording = requireNotNull(recorder)
                    val callbackRef = object : AudioManager.AudioRecordingCallback() {
                        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                            val mine = configs.firstOrNull { it.clientAudioSessionId == recording.audioSessionId } ?: return
                            sessions?.inputSilenced(current.toLong(), mine.isClientSilenced)
                        }
                    }
                    callback = callbackRef
                    recording.registerAudioRecordingCallback({ command -> command.run() }, callbackRef)
                }
                routeListener = android.media.AudioRouting.OnRoutingChangedListener { event ->
                    val actual = event.routedDevice
                    val lost = preferredInput != null && actual?.id != preferredInput.id
                    sessions?.inputRouteChanged(current.toLong(), lost)
                }.also { listener ->
                    recorder.addOnRoutingChangedListener(listener, Handler(Looper.getMainLooper()))
                }
                recorder.startRecording()
                if (sessions != null && !sessions.inputStarted(requestId, current.toLong(), "record-${recorder.audioSessionId}")) {
                    // The intent was revoked while starting: close this handle, deliver nothing.
                    errorMessage = "麦克风请求已撤销"
                } else {
                    val buffer = ShortArray(FRAME_SAMPLES)
                    var named = false
                    while (running && current == generation) {
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (!running || current != generation) break
                        if (read <= 0) {
                            if (read < 0) {
                                if (running) {
                                    errorMessage = "麦克风读取中断 ($read)"
                                    sessions?.inputReadFailed(current.toLong())
                                }
                                break
                            }
                            continue
                        }
                        if (sessions != null && !sessions.allowsFrames(current.toLong())) break
                        val actual = if (!named || preferredInput != null) recorder.routedDevice else null
                        if (!named) {
                            // Which microphone this really is: the log must be able to tell headset from phone.
                            named = true
                            Logs.add("Microphone input: requested=${preferredInput?.type} actual=${actual?.type} id=${actual?.id} ${actual?.productName ?: "unknown"}")
                        }
                        if (preferredInput != null && actual?.id != preferredInput.id) {
                            sessions?.inputRouteChanged(current.toLong(), lost = true)
                            error("所选麦克风不可用或已断开（实际输入类型：${actual?.type ?: "未知"}）")
                        }
                        onFrame(buffer.copyOf(read))
                    }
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                callback?.let { cb -> recorder?.let { runCatching { it.unregisterAudioRecordingCallback(cb) } } }
            }
            routeListener?.let { listener -> recorder?.let { runCatching { it.removeOnRoutingChangedListener(listener) } } }
            recorder?.let {
                runCatching { it.stop() }
                runCatching { it.release() }.onFailure { releaseFailed = true }
            }
            resourceWorkers.decrementAndGet()
            // Only after AudioRecord is gone may the coordinator treat the old handle as released.
            if (releaseFailed) sessions?.cancelInput(requestId)
            else sessions?.finishInput(requestId, current.toLong())
            notifyReleased()
            if (Thread.currentThread() === worker) worker = null
        }

        if (errorMessage != null && current == generation) {
            onError(errorMessage)
        }
    }
}
