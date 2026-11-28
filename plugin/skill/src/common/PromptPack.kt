package com.mindtravel.reduction.harness.prompts

enum class PromptKind { TEXT, WORKFLOW, SKILL }

internal expect fun promptDigest(source: String): String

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
        source=text, sha256=promptDigest(text),
        description=if (isSkill) skillParts(text).first ?: description else description)

    companion object {
        fun text(id: String, source: String) = PromptResource(id,PromptKind.TEXT,"",promptDigest(source),source)

        private val skillHeader = Regex("""\A---\r?\n([\s\S]*?)\r?\n---\r?\n""")

        private fun skillParts(source: String): Pair<String?,String> {
            val header = skillHeader.find(source) ?: return null to source
            val description = header.groupValues[1].lineSequence()
                .firstOrNull { it.startsWith("description:") }?.substringAfter(':')?.trim()?.takeIf(String::isNotBlank)
            return description to source.substring(header.range.last + 1).trimStart()
        }
    }
}

enum class PromptRole(internal val wire: String) {
    STAFF("staff"), REVIEWER("reviewer")
}

object PromptPack {
    private val byId = packagedResources.associateBy { it.id }
    @kotlin.concurrent.Volatile
    private var sourceResolver:((PromptResource)->String?)?=null

    fun useSourceResolver(provider:((PromptResource)->String?)?) { sourceResolver=provider }
    private fun resolve(resource:PromptResource):PromptResource = sourceResolver?.invoke(resource)?.let(resource::withSource) ?: resource
    val definitions: List<PromptResource> get() = packagedResources
    fun resource(id: String): PromptResource = resolve(requireNotNull(byId[id]) { "Unknown prompt resource: $id" })
    val backgroundHandoff: String get() = resource("handoff/background").body
    // These are the existing Staff-selectable skills, not every resource whose content format is a skill.
    val skills: List<PromptResource> get() = packagedSkillIds.map(::resource)

    fun skill(name: String): PromptResource {
        require("skill/$name" in packagedSkillIds) { "Unknown skill: $name" }
        return resource("skill/$name")
    }

    fun compose(role: PromptRole, selectedSkills: List<String> = emptyList()): List<PromptResource> =
        packagedProfiles.getValue(role.wire).map(::resource) + selectedSkills.distinct().map(::skill)

    fun assistant(supplement: PromptResource?, canDelegate: Boolean): List<PromptResource> =
        listOfNotNull(resource("workflow/assistant"),supplement,
            resource(if (canDelegate) "workflow/assistant-dialogue" else "workflow/chat"))

    fun render(parts: List<PromptResource>, separator: String = "\n\n",
               body: (PromptResource) -> String = { if (it.isSkill) "【${it.id}】\n${it.body}" else it.body }): String =
        parts.joinToString(separator,transform=body)
}
