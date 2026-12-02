package com.mindtravel.reduction.runtime.api.audio

/**
 * Where synthesised speech goes to be heard: the phone's audio queue, or a browser on
 * a computer. Speech arrives a piece at a time and is played in the order it arrives.
 */
interface SpeechOutput {
    /**
     * Begins a stretch of speech. [onStart] runs when the first piece sounds, [onDone] when
     * the last has been heard. The returned token belongs to this stretch alone: a piece or
     * an end handed over with an older token is ignored, so speech that was stopped cannot
     * come back after a newer stretch has begun.
     */
    fun start(onStart: () -> Unit, onDone: () -> Unit): Long

    /** Hands over PCM for [token], waiting while enough is already queued. False once that stretch has stopped. */
    suspend fun send(pcm: ByteArray, token: Long): Boolean

    /** No more PCM is coming for [token]; onDone follows when what was sent has been played. */
    fun finish(token: Long)

    /** Silences the speech now. No callback follows. */
    fun stop()
}
