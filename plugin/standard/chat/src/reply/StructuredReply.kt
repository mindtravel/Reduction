package com.mindtravel.reduction.plugin.standard.chat.reply

import org.json.JSONObject

/** The only terminal answer shape the host accepts from the assistant. */
data class StructuredReply(val speechSummary: String, val fullReply: String) {
    fun toJson(): JSONObject = JSONObject().put(SPEECH, speechSummary).put(FULL, fullReply)

    init {
        require(speechSummary.isNotBlank()) { "speech_summary 不能为空" }
        require(fullReply.isNotBlank()) { "full_reply 不能为空" }
    }

    companion object {
        const val SPEECH = "speech_summary"
        const val FULL = "full_reply"

        fun parse(raw: String): StructuredReply? = runCatching {
            val json = JSONObject(raw)
            require(json.keySet() == setOf(SPEECH, FULL)) { "答复字段不完整" }
            StructuredReply(json.getString(SPEECH), json.getString(FULL))
        }.getOrNull()
    }
}
