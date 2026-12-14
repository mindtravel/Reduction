package com.mindtravel.reduction.runtime.api.audio

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan

/**
 * What a conversation needs from speech, without knowing how it is synthesised or played.
 * One utterance at a time, identified by an id the UI sees in the TTS events.
 */
interface SpeechController {
    /**
     * Reserves speech for a streamed reply. Text follows through [push]; [close] marks the end.
     * [onEnd] runs once when this reply has nothing more to say, whether it was spoken or not.
     */
    fun open(id: String, diagnostic: DiagnosticSpan? = null, onEnd: () -> Unit)

    fun push(id: String, text: String)

    /** Drops what was said so far in this reply; text pushed afterwards is spoken afresh. */
    fun restart(id: String)

    fun close(id: String)

    /** Silences the current utterance. [notify] tells the UI the user asked for it. */
    fun stop(notify: Boolean)

    /** Drops task results waiting for a quiet moment; clearing history uses this. */
    fun discardPending() {}
}
