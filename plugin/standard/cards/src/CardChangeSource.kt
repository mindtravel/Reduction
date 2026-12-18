package com.mindtravel.reduction.plugin.standard.cards

import org.json.JSONObject

/** A card change carries only its kind and, when known, a short label (at most 20 characters). */
data class CardChangeSource(val kind: String, val label: String? = null) {
    fun toJson(): JSONObject = JSONObject().put("kind", kind).apply { label?.let { put("label", it) } }

    companion object {
        const val SELF = "self"
        const val ASSISTANT = "assistant"
        const val DEVICE = "device"
        const val IMPORT = "import"
        /** Background card tidying; nothing writes with it yet. */
        const val ORGANIZER = "organizer"
        private val kinds = setOf(SELF, ASSISTANT, DEVICE, IMPORT, ORGANIZER)

        fun self() = CardChangeSource(SELF)
        fun assistant(label: String? = null) = CardChangeSource(ASSISTANT, shortLabel(label))
        fun device(label: String? = null) = CardChangeSource(DEVICE, shortLabel(label))
        fun import() = CardChangeSource(IMPORT)
        fun organizer(label: String? = null) = CardChangeSource(ORGANIZER, shortLabel(label))

        fun shortLabel(raw: String?): String? {
            val clean = raw?.replace(Regex("[\\s\\p{Cc}]+"), " ")?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val points = clean.codePoints().limit(20).toArray()
            return String(points, 0, points.size)
        }

        fun fromJson(value: JSONObject): CardChangeSource? {
            if (value.keys().asSequence().any { it != "kind" && it != "label" }) return null
            val kind = value.optString("kind")
            if (kind !in kinds) return null
            if (!value.has("label")) return CardChangeSource(kind)
            val label = shortLabel(value.opt("label") as? String ?: return null) ?: return null
            return CardChangeSource(kind, label)
        }
    }
}
