package com.mindtravel.reduction.runtime.api.audio

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import java.util.concurrent.ConcurrentHashMap

/** The short things the assistant says by itself, without the model: an acknowledgement, and why there is no answer. */
enum class Cue(val text: String) {
    OK("好的。"),

    /** The request did not get through; it is being sent again. */
    RETRYING("网络不太好，正在重试。"),

    /** The request did not get through at all. */
    NO_NETWORK("网络不通，没能回答，请稍后再说一遍。"),

    /** The answer failed for another reason. */
    FAILED("出错了，没能回答。"),

    /** Nothing intelligible was recorded. */
    NOT_HEARD("没听清，请再说一遍。")
}

/** What a chat turn needs from speech; the voice plugin owns synthesis and playback. */
interface SpeechEngine {
    fun open(id: String, diagnostic: DiagnosticSpan?, onEnd: () -> Unit)
    fun push(id: String, text: String)
    fun restart(id: String)
    fun close(id: String)
    fun stop(notify: Boolean)
}

/** No device, no synthesis: callbacks finish the way an utterance does when speech is turned off. */
class SilentSpeechEngine : SpeechEngine {
    private val endings = ConcurrentHashMap<String, () -> Unit>()

    override fun open(id: String, diagnostic: DiagnosticSpan?, onEnd: () -> Unit) {
        endings[id] = onEnd
    }

    override fun push(id: String, text: String) = Unit

    override fun restart(id: String) = Unit

    override fun close(id: String) {
        endings.remove(id)?.invoke()
    }

    override fun stop(notify: Boolean) {
        endings.clear()
    }
}
