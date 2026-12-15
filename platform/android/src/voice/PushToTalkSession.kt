package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.plugin.standard.voice.EndWords

import com.mindtravel.reduction.logging.audit.VoiceTrace

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.WavCapture
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.config.SettingsGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PushToTalkSession(
    private val settingsRepository: SettingsGateway,
    private val audioGateway: AudioGateway,
    private val wavRecorder: WavCapture,
    /** Keeps a recording, with what was heard in it, for later use. */
    private val keepRecording: (session: String, kind: String, wav: ByteArray, heard: String) -> Unit,
    private val emitter: EventSink,
    private val scope: CoroutineScope,
    private val diagnosticLog: () -> com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current },
    private val onActiveChange: (Boolean) -> Unit = {},
    private val onCaptureBound: (String, String) -> Unit = { _, _ -> }
) {
    private class Take(val id: String, val captureEnded: () -> Unit, val diagnostics: VoiceDiagnostics) {
        var finishing = false
    }

    @Volatile private var current: Take? = null

    @Synchronized
    fun start(id: String, captureEnded: () -> Unit = {}): Boolean {
        val observed = VoiceDiagnostics("android.push-to-talk",diagnosticLog()).also { it.bind(id) }
        observed.traceId.takeIf(String::isNotBlank)?.let { onCaptureBound(id, it) }
        if (current != null || wavRecorder.isRecording()) {
            observed.failed("busy_before_resource_acquisition",true)
            emitter.onError(id, "正在处理上一段语音")
            return false
        }

        val settings = settingsRepository.load()
        observed.registerSecret(settings.apiKey)
        if (settings.apiKey.isBlank()) {
            observed.failed("missing_api_key_before_resource_acquisition",true)
            emitter.onError(id, "语音录入需要配置语音 API Key")
            return false
        }

        VoiceTrace.start(id)
        val blocked = when (wavRecorder.access()) {
            MicrophoneAccess.PERMISSION_REQUIRED -> "需要麦克风权限"
            MicrophoneAccess.UNAVAILABLE -> "所选麦克风不可用或已断开"
            MicrophoneAccess.AVAILABLE -> null
        }
        if (blocked != null) {
            observed.failed(blocked,true)
            emitter.onError(id, blocked)
            return false
        }
        val take = Take(id, captureEnded,observed)
        current = take
        onActiveChange(true)
        val started = wavRecorder.startRecording(onFailure = { message ->
            scope.launch { captureFailed(take, message) }
        })
        if (!started) {
            observed.failed("wav_capture_start_failed",wavRecorder.resourceReleased() == true)
            current = null
            onActiveChange(false)
            emitter.onError(id, "无法启动录音")
            return false
        }
        wavRecorder.onResourceReleased { observed.released(true,"wav.resource_release_callback") }
        emitter.onRecordingStart(id)
        return true
    }

    @Synchronized
    private fun captureFailed(take: Take, message: String) {
        if (current !== take || take.finishing) return
        current = null
        onActiveChange(false)
        if (wavRecorder.isRecording()) wavRecorder.cancelRecording()
        take.diagnostics.failed(message,wavRecorder.resourceReleased() == true)
        wavRecorder.capturedAudio()?.let(take.diagnostics::audio)
        take.captureEnded()
        emitter.onError(take.id, message)
    }

    fun stopAndTranscribe(id: String) {
        val take = current ?: return
        if (take.id == id) scope.launch { finish(take) }
    }

    fun isActive(): Boolean = current != null

    /**
     * The system took the input while this take was recording. End the take without a
     * submission: releasing the button afterwards must not send a partial or reset take.
     */
    @Synchronized
    fun interruptFromSystem(message: String = "音频被系统打断") {
        val take = current?.takeIf { !it.finishing } ?: return
        current = null
        take.diagnostics.failed(message, wavRecorder.resourceReleased() == true)
        wavRecorder.cancelRecording()
        wavRecorder.capturedAudio()?.let(take.diagnostics::audio)
        take.captureEnded()
        emitter.onError(take.id, message)
    }

    @Synchronized
    fun cancel(id: String) {
        if (current?.id == id) cancel()
    }

    @Synchronized
    fun cancel() {
        val take = current
        current = null
        if (take != null) onActiveChange(false)
        take?.diagnostics?.cancelRequested()
        wavRecorder.cancelRecording()
        wavRecorder.capturedAudio()?.let { take?.diagnostics?.audio(it) }
        take?.diagnostics?.released(wavRecorder.resourceReleased() == true,"wav.cancel_returned_and_resource_owner_released")
        if (take != null && !take.finishing) take.captureEnded()
    }

    @Synchronized
    fun cancelActive() {
        if (current?.finishing != true) cancel()
    }

    fun dispose() = cancel()

    private suspend fun finish(take: Take) {
        val capture = synchronized(this) {
            if (current !== take || take.finishing) return
            take.finishing = true
            VoiceTrace.mark(take.id, "release")
            runCatching { wavRecorder.stopRecording() }
        }
        val id = take.id
        val released = wavRecorder.resourceReleased() == true
        val stopped = capture.getOrNull()
        val evidence = stopped ?: wavRecorder.capturedAudio()
        take.captureEnded()
        try {
            withContext(Dispatchers.IO) {
                evidence?.let { wav ->
                    if (wav.isNotEmpty()) take.diagnostics.ready("nonempty_wav_readback")
                    take.diagnostics.audio(wav)
                }
                take.diagnostics.released(released,"wav.stop_returned_and_resource_owner_released")
            }
            if (current !== take) return
            val wav = capture.getOrThrow()
            if (wav == null || wav.size < 1_000) {
                VoiceTrace.mark(id, "asrfailed")
                emitter.onAsrResult(id, false, "没有录到声音，请再试一次")
                return
            }
            transcribe(take, wav)
        } catch (t: Throwable) {
            take.diagnostics.context?.failure("capture.transcription.failed",t,org.json.JSONObject().put("submissionId",id))
            if (current !== take) return
            Logs.add("ASR failed: ${t.message}")
            VoiceTrace.mark(id, "asrfailed")
            emitter.onAsrResult(id, false, t.message ?: "识别失败")
        } finally {
            synchronized(this) {
                if (current === take) {
                    current = null
                    onActiveChange(false)
                }
            }
        }
    }

    private suspend fun transcribe(take: Take, wav: ByteArray) {
        val id = take.id
        val settings = withContext(Dispatchers.IO) { settingsRepository.load() }
        if (current !== take) return
        if (settings.apiKey.isBlank()) {
            VoiceTrace.mark(id, "asrfailed")
            emitter.onAsrResult(id, false, "语音录入需要配置语音 API Key")
            return
        }
        emitter.onStatus(id, "识别中")
        VoiceTrace.mark(id, "asrstart")
        val raw = withContext(Dispatchers.IO) {
            try { audioGateway.transcribe(settings.apiKey, wav) } catch (e: Exception) {
                keepRecording(id, "talk", wav, "")
                throw e
            }
        }
        take.diagnostics.context?.event("capture.transcription",org.json.JSONObject().put("captureId",take.diagnostics.captureId)
            .put("submissionId",id).put("raw",raw).put("text",clean(raw)).put("status",if(clean(raw).isBlank()) "empty" else "ok")
            .put("acceptedByCurrentTake",current === take))
        if (current !== take) return
        val text = clean(raw)
        if (text.isNotBlank()) VoiceTrace.mark(id, "asrend")
        withContext(Dispatchers.IO) { keepRecording(id, "talk", wav, text) }
        if (current !== take) return
        if (text.isBlank()) {
            VoiceTrace.mark(id, "asrfailed")
            emitter.onAsrResult(id, false, "没有识别到内容，请重说")
        } else {
            emitter.onAsrResult(id, true, text)
        }
    }

    private fun clean(raw: String): String {
        val body = EndWords.strip(raw)
        return (body ?: raw).trim()
    }
}
