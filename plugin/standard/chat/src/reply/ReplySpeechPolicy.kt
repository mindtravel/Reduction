package com.mindtravel.reduction.plugin.standard.chat.reply

object ReplySpeechPolicy {
    const val CONTRACT_FAILED = "chat.speech.contract_failed"
    const val MISSING_SPEECH_MARKER = "missing_speech_marker"

    fun decide(contract: Boolean, speech: String, response: String): ReplyContent =
        if (contract) ReplyContent(response, speech) else ReplyContent(response, "")

    fun failure(): Pair<String, String> = CONTRACT_FAILED to MISSING_SPEECH_MARKER
}
