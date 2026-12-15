package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.runtime.api.audio.SpeechPlaybackFact

import com.mindtravel.reduction.logging.audit.VoiceTrace

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache

/**
 * Owns what is being spoken. One utterance at a time, identified by an id that the
 * UI sees in onTtsStart / onTtsDone / onTtsError / onTtsStopped.
 */
class SpeechController(
    private val settingsRepository: SettingsGateway,
    private val streamer: ReplyStreamer,
    private val cache: TtsCache,
    private val emitter: EventSink
) : com.mindtravel.reduction.runtime.api.audio.SpeechController {
    private val lock = Any()
    private var activeId: String? = null
    @Volatile var playingId: String? = null
        private set
    private var onEnd: (() -> Unit)? = null
    private var streaming = false
    private var openedAt = 0L
    private var firstAudioAt = 0L
    private var diagnosticContext: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null
    private var eligibilityRecorded = false
    private class Deferred(val id: String, val text: String, val diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?)
    private var deferred: Deferred? = null
    private val holds = HashSet<String>()

    /**
     * Reserves speech for a streamed reply. Text follows through [push]; [close] marks the end.
     * [onEnd] runs once when this reply has nothing more to say, whether it was spoken or not.
     */
    override fun open(id: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, onEnd: () -> Unit) {
        stop(notify = false)
        synchronized(lock) {
            activeId = id
            this.onEnd = onEnd
            streaming = false
            openedAt = System.currentTimeMillis()
            firstAudioAt = 0L
            diagnosticContext = diagnostic
            eligibilityRecorded = false
        }
    }

    override fun push(id: String, text: String) {
        synchronized(lock) {
            if (id != activeId) return
            if (!streaming) {
                val settings = settingsRepository.load()
                val ttsHandle = settingsRepository.audioHandle("tts")
                if (!settings.autoSpeak || (settings.voice != "android-system" && ttsHandle.isBlank())) {
                    if (!eligibilityRecorded) diagnosticContext?.event("speech.skipped", org.json.JSONObject()
                        .put("speechOwnerId", id).put("reason", if (!settings.autoSpeak) "disabled" else "missing_api_key"))
                    eligibilityRecorded = true
                    return
                }
                begin(id, ttsHandle, settings.voice)
            }
            streamer.push(text)
        }
    }

    /** Drops what was said so far in this reply; text pushed afterwards is spoken afresh. */
    override fun restart(id: String) {
        synchronized(lock) {
            if (id != activeId || !streaming) return
            Logs.add("Speech restart id=$id after=${System.currentTimeMillis() - openedAt}ms")
            playingId = null
            streaming = false
        }
        streamer.stop()
    }

    override fun close(id: String) {
        val spoken = synchronized(lock) {
            if (id != activeId) return
            if (streaming) streamer.finish()
            streaming
        }
        if (!spoken) end(id)
    }

    /** Reads [text] aloud regardless of the auto-speak setting. */
    fun speak(id: String, text: String) {
        val settings = settingsRepository.load()
        val ttsHandle = settingsRepository.audioHandle("tts")
        speak(id, text, ttsHandle, settings.voice)
    }

    fun previewVoice(id: String, apiKey: String, voice: String) {
        speak(id, "你好，我是 Reduction，现在正在测试朗读。", settingsRepository.previewAudioHandle(apiKey), voice)
    }

    private fun speak(id: String, text: String, apiKey: String, voice: String) {
        stop(notify = false)
        if (voice !in AppSettings.SUPPORTED_VOICES) {
            rejected(id,text,apiKey,voice,"unknown_voice")
            emitter.onTtsError(id, "未知音色")
            return
        }
        if (voice != "android-system" && apiKey.isBlank()) {
            rejected(id,text,apiKey,voice,"missing_api_key")
            emitter.onTtsError(id, "所选朗读声音需要配置语音 API Key")
            return
        }
        synchronized(lock) { read(id, text, apiKey, voice) }
    }
    private fun rejected(id: String, text: String, apiKey: String, voice: String, reason: String) {
        val observation=SpeechDiagnostics(com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current,id,voice,apiKey)
        observation.text(text)
        observation.failed(IllegalArgumentException(reason))
        observation.observation(SpeechPlaybackFact("failed",true,org.json.JSONObject().put("boundary","speech.validation").put("playbackStarted",false)))
        observation.workerEnded(false)
    }

    /** A background delivery can speak when automatic reading is on, now or after the current speech or recording. */
    fun autoReadIfIdle(id: String, text: String, diagnosticContext: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null) {
        val settings = settingsRepository.load()
        val ttsHandle = settingsRepository.audioHandle("tts")
        if (!settings.autoSpeak || (settings.voice != "android-system" && ttsHandle.isBlank())) {
            diagnosticContext?.event("speech.skipped",org.json.JSONObject().put("speechOwnerId",id)
                .put("reason",if(!settings.autoSpeak) "disabled" else "missing_api_key"))
            return
        }
        synchronized(lock) {
            if (activeId == null && holds.isEmpty()) {
                read(id, text, ttsHandle, settings.voice,diagnosticContext)
            } else {
                deferred = deferred?.let { Deferred(it.id, it.text + "\n" + text, it.diagnostic) } ?: Deferred(id, text, diagnosticContext)
            }
        }
    }

    /** Marks a platform activity that must finish before a waiting task result is read. */
    fun hold(reason: String, active: Boolean) {
        val idle = synchronized(lock) {
            if (active) holds.add(reason) else holds.remove(reason)
            !active && holds.isEmpty() && activeId == null
        }
        if (idle) drain()
    }

    override fun discardPending() {
        synchronized(lock) { deferred = null }
    }

    private fun drain() {
        synchronized(lock) {
            if (activeId != null || holds.isNotEmpty()) return
            val next = deferred ?: return
            deferred = null
            val settings = settingsRepository.load()
            val ttsHandle = settingsRepository.audioHandle("tts")
            if (!settings.autoSpeak || (settings.voice != "android-system" && ttsHandle.isBlank())) {
                next.diagnostic?.event("speech.skipped", org.json.JSONObject().put("speechOwnerId", next.id)
                    .put("reason", if (!settings.autoSpeak) "disabled" else "missing_api_key"))
                return
            }
            read(next.id, next.text, ttsHandle, settings.voice, next.diagnostic)
        }
    }

    private fun read(id: String, text: String, apiKey: String, voice: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null) {
        activeId = id
        diagnosticContext = diagnostic
        onEnd = null
        openedAt = System.currentTimeMillis()
        firstAudioAt = 0L
        begin(id, apiKey, voice,diagnostic)
        streamer.push(text)
        streamer.finish()
    }

    /** Silences the current utterance. [notify] tells the UI the user asked for it. */
    override fun stop(notify: Boolean) {
        val now = System.currentTimeMillis()
        val (id, callback) = synchronized(lock) {
            val stopping = activeId
            var finished: (() -> Unit)? = null
            if (stopping != null) {
                Logs.add(
                    "Speech stop id=$stopping notify=$notify sinceOpen=${now - openedAt}ms " +
                        "sinceFirstAudio=${if (firstAudioAt == 0L) -1 else now - firstAudioAt}ms"
                )
                activeId = null
                diagnosticContext = null
                finished = onEnd
                onEnd = null
            }
            playingId = null
            streaming = false
            stopping to finished
        }
        streamer.stop()
        if (notify) discardPending()
        callback?.invoke()
        if (notify) emitter.onTtsStopped(id.orEmpty())
    }

    fun clearCache(): String {
        val bytes = try { cache.clear() } catch (error: Exception) {
            if (error !is java.io.IOException && error !is SecurityException) throw error
            Logs.add("TTS cache clear failed: " + error.javaClass.simpleName)
            return "音频缓存未全部清除，请重试"
        }
        Logs.add("TTS cache cleared bytes=$bytes")
        return "已清理 %.1f MB 音频缓存".format(bytes / 1024.0 / 1024.0)
    }

    fun cacheSizeMb(): Double = cache.size() / 1024.0 / 1024.0

    fun dispose() = stop(notify = false)

    private fun begin(id: String, apiKey: String, voice: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = diagnosticContext) {
        Logs.add("TTS stream start voice=$voice")
        streaming = true
        streamer.start(apiKey, voice, object : ReplyStreamer.Events {
            override fun onFirstAudio() {
                val now = System.currentTimeMillis()
                synchronized(lock) { if (id == activeId) firstAudioAt = now }
                Logs.add("Speech first audio id=$id after=${now - openedAt}ms")
                VoiceTrace.mark(id, "audio")
            }
            override fun onStart() {
                synchronized(lock) {
                    if (id != activeId || !streaming) return
                    playingId = id
                }
                emitter.onTtsStart(id)
            }

            override fun onDone() {
                end(id) { emitter.onTtsDone(id) }
            }

            override fun onError(message: String) {
                end(id) { emitter.onTtsError(id, message) }
            }
        },speechId=id,diagnosticContext=diagnostic)
    }

    private fun isActive(id: String): Boolean = synchronized(lock) { id == activeId }

    private fun end(id: String, drain: Boolean = true, then: (() -> Unit)? = null) {
        val callback = synchronized(lock) {
            if (id != activeId) return
            activeId = null
            playingId = null
            diagnosticContext = null
            streaming = false
            onEnd.also { onEnd = null }
        }
        then?.invoke()
        callback?.invoke()
        if (drain) drain()
    }
}
