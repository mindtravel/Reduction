package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONObject

/** Ordered rules shared by attachment conversion and the generated CARD route documentation. */
internal object CardAttachmentRoutes {
    enum class Kind {
        TEXT, SOURCE, MARKDOWN, IMAGE, AUDIO, VIDEO, PDF, FILE;

        val mediaGroup: String? get() = when (this) {
            IMAGE, AUDIO, VIDEO -> name.lowercase()
            else -> null
        }
        val takesText: Boolean get() = this == TEXT || this == SOURCE || this == MARKDOWN
    }

    private class Rule(rule: JSONObject) {
        val kind = Kind.valueOf(rule.getString("kind").uppercase())
        val fallback = rule.optBoolean("fallback")
        private val mime = rule.strings("mime")
        private val mimeGroups = rule.strings("mimeGroups")
        private val mimePrefixes = rule.strings("mimePrefixes")
        private val extensions = rule.strings("extensions")
        private val extensionWhenMime = rule.strings("extensionWhenMime")

        fun matches(type: String, extension: String) = fallback || type in mime ||
            type.substringBefore('/') in mimeGroups || mimePrefixes.any(type::startsWith) ||
            extension in extensions && (extensionWhenMime.isEmpty() || type in extensionWhenMime)
    }

    private val spec = JSONObject(requireNotNull(javaClass.getResourceAsStream("attachment-routes.json"))
        .bufferedReader(Charsets.UTF_8).use { it.readText() })
    private val rules = spec.getJSONArray("rules").let { items ->
        require(spec.getInt("schema") == 1)
        List(items.length()) { Rule(items.getJSONObject(it)) }.also { rules ->
            require(rules.last().kind == Kind.FILE && rules.last().fallback && rules.dropLast(1).none { it.fallback })
        }
    }
    private val legacyMarkdownMedia = spec.getJSONObject("legacyMarkdownMedia")

    fun classify(name: String, type: String): Kind = classifyExtension(extension(name), type)

    /** Historical Markdown used its own media syntax. Keep the stored-document conversion compatible. */
    fun legacyMarkdownMediaTag(reference: String): String {
        val extension = extension(reference)
        return when (legacyMarkdownMedia.optString(extension, classifyExtension(extension, "").mediaGroup.orEmpty())) {
            "audio" -> "audio"
            "video" -> "video"
            else -> "img"
        }
    }

    private fun classifyExtension(extension: String, type: String): Kind {
        val mime = type.substringBefore(';').trim().lowercase()
        return rules.first { it.matches(mime, extension) }.kind
    }

    private fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    private fun JSONObject.strings(key: String): Set<String> = optJSONArray(key)?.let { array ->
        (0 until array.length()).map(array::getString).toSet()
    }.orEmpty()
}
