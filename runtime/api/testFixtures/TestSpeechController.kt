package com.mindtravel.reduction.runtime.api.audio

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan

/** The one speech double: nothing is played, but what was opened, pushed and ended is kept. */
open class TestSpeechController : SpeechController {
    val opened = mutableListOf<String>()
    val pushes = mutableListOf<Pair<String, String>>()
    val endings = mutableMapOf<String, () -> Unit>()

    override fun open(id: String, diagnostic: DiagnosticSpan?, onEnd: () -> Unit) {
        opened += id
        endings[id] = onEnd
    }

    override fun push(id: String, text: String) {
        pushes += id to text
    }

    override fun restart(id: String) = Unit

    override fun close(id: String) {
        endings.remove(id)?.invoke()
    }

    override fun stop(notify: Boolean) {
        endings.clear()
    }
}
