package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.plugin.standard.voice.model.DoubaoRealtime
import com.mindtravel.reduction.runtime.api.ApiException

/**
 * Where a realtime reply's text goes: one provider connection for the whole reply, audio chunks
 * forwarded as they arrive. The classic path (whole-sentence synthesis + cache) does not use this.
 */
interface StreamingSpeech {
    /** Speaks one sentence/clause; returns false when it was interrupted before the provider finished. */
    suspend fun speak(text: String, emit: suspend (ByteArray) -> Boolean): Boolean
    fun finish()
    fun stop()
}

/** Doubao's dialogue endpoint as the realtime "say" chain. Reads the sealed credential at use time. */
class DoubaoSpeech(
    private val realtime: DoubaoRealtime,
    private val credential: () -> String,
    private val voice: () -> String
) : StreamingSpeech {
    @Volatile private var session: DoubaoRealtime.Speak? = null
    private val lock = Any()

    override suspend fun speak(text: String, emit: suspend (ByteArray) -> Boolean): Boolean {
        if (text.isBlank()) return true
        val current = synchronized(lock) {
            session ?: run {
                val key = credential()
                if (key.isBlank()) throw ApiException("实时语音需要配置豆包 API 密钥")
                realtime.speak(key, voice().ifBlank { null }).also { session = it }
            }
        }
        return current.say(text, emit)
    }

    override fun finish() {
        val current = synchronized(lock) { session.also { session = null } } ?: return
        current.finish()
    }

    override fun stop() {
        val current = synchronized(lock) { session.also { session = null } } ?: return
        current.cancel()
    }

    /** The sentence currently on the wire, so a test can assert its reader really exits. */
    internal fun currentSession(): DoubaoRealtime.Speak? = synchronized(lock) { session }
}
