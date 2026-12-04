package com.mindtravel.reduction.plugin.standard.chat.reply

class SpeechResponseSplitter {
    data class Chunk(val speech: String, val response: String)

    private enum class Mode { DETECT, CONTRACT, LEGACY }
    private enum class Stage { SPEECH, BEFORE_RESPONSE, RESPONSE }

    private var mode = Mode.DETECT
    private var stage = Stage.SPEECH
    private var finished = false
    private val pending = StringBuilder()
    private val speechText = StringBuilder()
    private val responseText = StringBuilder()

    val speech: String get() = speechText.toString()
    val response: String get() = responseText.toString()
    val isContract: Boolean get() = mode == Mode.CONTRACT

    fun push(token: String): Chunk {
        if (finished) return Chunk("", "")
        pending.append(token)
        return drain(final = false)
    }

    fun finish(): Chunk {
        if (finished) return Chunk("", "")
        var chunk = drain(final = true)
        if (mode == Mode.CONTRACT && responseText.isEmpty() && speechText.isNotEmpty()) {
            val mirror = speechText.toString()
            responseText.append(mirror)
            chunk = Chunk(chunk.speech, chunk.response + mirror)
        }
        finished = true
        return chunk
    }

    private fun drain(final: Boolean): Chunk {
        if (mode == Mode.DETECT) detect(final)
        return when (mode) {
            Mode.DETECT -> Chunk("", "")
            Mode.LEGACY -> {
                if (pending.isEmpty()) Chunk("", "") else {
                    val text = pending.toString()
                    pending.setLength(0)
                    speechText.append(text)
                    responseText.append(text)
                    Chunk(text, text)
                }
            }
            Mode.CONTRACT -> drainContract(final)
        }
    }

    private fun detect(final: Boolean) {
        val raw = pending.toString()
        val trimmed = raw.trimStart()
        if (trimmed.isEmpty()) {
            if (final) mode = Mode.LEGACY
            return
        }
        if (trimmed.startsWith(SPEECH_MARK)) {
            mode = Mode.CONTRACT
            stage = Stage.SPEECH
            pending.delete(0, raw.indexOf(SPEECH_MARK) + SPEECH_MARK.length)
            return
        }
        if (!final && SPEECH_MARK.startsWith(trimmed)) return
        mode = Mode.LEGACY
    }

    private fun drainContract(final: Boolean): Chunk {
        val outSpeech = StringBuilder()
        val outResponse = StringBuilder()
        loop@ while (true) {
            when (stage) {
                Stage.SPEECH -> {
                    val index = pending.indexOf(RESPONSE_MARK)
                    if (index >= 0) {
                        outSpeech.append(pending, 0, index)
                        pending.delete(0, index + RESPONSE_MARK.length)
                        stage = Stage.BEFORE_RESPONSE
                        continue@loop
                    }
                    if (final) {
                        outSpeech.append(pending)
                        pending.setLength(0)
                        stage = Stage.BEFORE_RESPONSE
                        continue@loop
                    }
                    val keep = RESPONSE_MARK.length - 1
                    if (pending.length > keep) {
                        val cut = pending.length - keep
                        outSpeech.append(pending, 0, cut)
                        pending.delete(0, cut)
                    }
                    break@loop
                }
                Stage.BEFORE_RESPONSE -> {
                    var first = 0
                    while (first < pending.length && pending[first].isWhitespace()) first++
                    if (first == pending.length && !final) break@loop
                    val separator = pending.substring(0, first)
                    if (separator.indexOf('\n') >= 0 || separator.indexOf('\r') >= 0) pending.delete(0, first)
                    stage = Stage.RESPONSE
                }
                Stage.RESPONSE -> {
                    outResponse.append(pending)
                    pending.setLength(0)
                    break@loop
                }
            }
        }
        speechText.append(outSpeech)
        responseText.append(outResponse)
        return Chunk(outSpeech.toString(), outResponse.toString())
    }

    companion object {
        const val SPEECH_MARK = "【口播】"
        const val RESPONSE_MARK = "【正文】"
    }
}
