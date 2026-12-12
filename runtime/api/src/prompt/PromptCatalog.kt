package com.mindtravel.reduction.runtime.api.prompt

enum class PromptKind { TEXT, WORKFLOW, SKILL }

/** Source text is immutable; its digest and interpretation travel together. */
data class PromptResource(val id: String, val kind: PromptKind, val description: String, val sha256: String,
                          val source: String, val configPath: String? = null) {
    val isSkill: Boolean get() = kind == PromptKind.SKILL
    val body: String get() = when(kind) {
        PromptKind.TEXT -> source
        PromptKind.WORKFLOW -> source.trim()
        PromptKind.SKILL -> skillParts(source).second
    }
    val reference: String get() = "$id@$sha256"

    fun withSource(text: String): PromptResource = if (text == source) this else copy(
        source=text, sha256=digest(text),
        description=if (isSkill) skillParts(text).first ?: description else description)

    companion object {
        fun text(id: String, source: String) = PromptResource(id,PromptKind.TEXT,"",digest(source),source)

        private fun digest(source: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private val skillHeader = Regex("""\A---\r?\n([\s\S]*?)\r?\n---\r?\n""")

        private fun skillParts(source: String): Pair<String?,String> {
            val header = skillHeader.find(source) ?: return null to source
            val description = header.groupValues[1].lineSequence()
                .firstOrNull { it.startsWith("description:") }?.substringAfter(':')?.trim()?.takeIf(String::isNotBlank)
            return description to source.substring(header.range.last + 1).trimStart()
        }
    }
}

/** Read-only prompt catalog used by standard features. */
interface PromptCatalog {
    fun resource(id: String): PromptResource
    fun assistant(supplement: PromptResource?, canDelegate: Boolean): List<PromptResource>
    fun render(parts: List<PromptResource>, separator: String = "\n\n",
               body: (PromptResource) -> String = { if (it.isSkill) "【${it.id}】\n${it.body}" else it.body }): String
}

/** Prompt override sources: cards and installed configuration supply text to the catalog. */
interface PromptCardSources {
    fun bindCards(reader: (PromptResource) -> String?)
    fun isRetiredDefault(resource: PromptResource, text: String): Boolean
}
