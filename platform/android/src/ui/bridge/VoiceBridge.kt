package com.mindtravel.reduction.ui.bridge

import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.feature.voice.RecordingController
import com.mindtravel.reduction.standard.voice.SpeechController
import com.mindtravel.reduction.feature.voice.VoiceRuntime

class VoiceBridge(
    private val recording: RecordingController,
    private val speech: SpeechController,
    private val voice: VoiceRuntime,
    private val journal: PersonalLog? = null
) {
    fun requestMicPermission() = recording.requestMicPermission()
    fun hasMicPermission() = recording.hasMicPermission()

    fun beginCapture(id: String) {
        journal?.action("voice.start", "", id)
        recording.startRecording(id)
    }

    fun submitCapture(id: String) {
        journal?.action("voice.stop", "", id)
        recording.stopAndTranscribe(id)
    }

    fun discardCapture(id: String) {
        journal?.action("voice.cancel", "", id)
        recording.cancelRecording(id)
    }

    fun cancelActiveRecording() {
        journal?.action("voice.cancel.active")
        recording.cancelActiveRecording()
    }

    fun voiceState(): String = voice.snapshot()
    fun voiceFinish() = voice.finishTurn()
    fun voiceCancel() = voice.cancel()

    fun speak(id: String, text: String) {
        journal?.action("tts.speak", "chars=${text.length}", id)
        speech.speak(id, text)
    }

    fun previewVoice(id: String, apiKey: String, voice: String) {
        speech.previewVoice(id, apiKey, voice)
    }

    fun stopSpeaking() {
        journal?.action("tts.stop")
        speech.stop(notify = true)
    }

    fun clearAudioCache(): String = speech.clearCache()
    fun cacheSizeMb(): Double = speech.cacheSizeMb()
}
