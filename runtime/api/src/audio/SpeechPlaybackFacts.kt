package com.mindtravel.reduction.runtime.api.audio

import org.json.JSONObject

data class SpeechPlaybackFact(val kind: String, val observed: Boolean, val evidence: JSONObject)

/** Optional observations from the output device, independent of the playback contract. */
interface SpeechPlaybackFacts {
    fun observePlayback(token: Long, observer: (SpeechPlaybackFact) -> Unit)
}
