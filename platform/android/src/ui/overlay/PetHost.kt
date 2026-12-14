package com.mindtravel.reduction.platform.android.ui.overlay

internal enum class PetMicrophoneAccess { READY, MISSING_KEY, NO_PERMISSION, UNAVAILABLE }
internal enum class PetCardAccess { OPENED, EMPTY, NO_PERMISSION }

internal interface PetHost {
    fun openPinnedCard(): PetCardAccess
    fun requestCapture(token: String)
    fun microphoneAccess(): PetMicrophoneAccess
    fun requestMicrophone(id: String)
    fun startRecording(id: String, captureEnded: () -> Unit): Boolean
    fun stopAndTranscribe(id: String)
    fun cancelRecording(id: String)
    fun sendVoice(id: String, text: String): Boolean
    fun sendText(text: String): Boolean
    fun tidy(text: String, done: (Result<String>) -> Unit)
}
