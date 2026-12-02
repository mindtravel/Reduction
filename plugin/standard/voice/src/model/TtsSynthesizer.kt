package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.AudioGateway

class TtsSynthesizer(
    private val audioApi: AudioGateway,
    private val cache: TtsCache
) {
    fun synthesize(apiKey: String, voice: String, text: String, observedSource: (String) -> Unit = {}): ByteArray {
        val scope = audioApi.cacheScope(apiKey)
        val cacheVoice = if (scope.isEmpty()) voice else "$scope/$voice"
        val cached = cache.get(cacheVoice, text)
        if (cached != null) {
            observedSource("cache")
            Logs.add("TTS cache hit chars=${text.length} bytes=${cached.size}")
            return cached
        }

        val pcm = audioApi.synthesize(apiKey, text, voice)
        observedSource("audio_provider")
        cache.put(cacheVoice, text, pcm)
        Logs.add("TTS cache miss chars=${text.length} bytes=${pcm.size}")
        return pcm
    }
}
