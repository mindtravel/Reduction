package com.mindtravel.reduction.plugin.standard.chat.reply

import org.json.JSONObject

/** The only terminal answer shape the host accepts from the assistant. */
data class StructuredReply(
    val summary: String,
    val spoken: String,
    val fullReply: String? = null
) {
    fun toJson(): JSONObject = JSONObject().put(SUMMARY, summary).put(SPOKEN, spoken).apply {
        fullReply?.let { put(FULL, it) }
    }

    init {
        require(summary.isNotBlank()) { "$SUMMARY 不能为空" }
        require(spoken.isNotBlank()) { "$SPOKEN 不能为空" }
        require(fullReply == null || fullReply.isNotBlank()) { "$FULL 不能为空" }
    }

    companion object {
        const val SUMMARY = "summary"
        const val SPOKEN = "spoken"
        const val FULL = "full_reply"

        private val KEYS = setOf(SUMMARY, SPOKEN, FULL)

        fun parse(raw: String): StructuredReply? = runCatching {
            val json = JSONObject(raw)
            require(json.keys().asSequence().toSet().all { it in KEYS }) { "答复字段不完整" }
            require(json.has(SUMMARY) && json.has(SPOKEN)) { "答复字段不完整" }
            StructuredReply(
                json.getString(SUMMARY),
                json.getString(SPOKEN),
                if (json.has(FULL)) json.getString(FULL) else null
            )
        }.getOrNull()
    }
}
