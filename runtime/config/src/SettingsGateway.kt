package com.mindtravel.reduction.runtime.config

interface SettingsGateway {
    fun load(): AppSettings

    /** Native adapters pin this value before acquiring audio. Test gateways retain their legacy API. */
    fun previewAudioHandle(legacyDraft: String): String = legacyDraft
    fun audioHandle(service: String): String = if (service == "realtime") "" else load().apiKey

}

/** Native-only binding. Keep the credential out of logs, settings JSON and cached filenames. */
class AudioServiceBinding(val handle: String, val endpoint: String, val credential: String, val legacy: Boolean)

/** Desktop-only Doubao binding; [handle] changes with the credential and voice so caches cannot cross them. */
class DoubaoAudioBinding(
    val handle: String,
    val credential: String,
    val voice: String,
    val transcriptionEndpoint: String,
    val dialogueEndpoint: String
)
