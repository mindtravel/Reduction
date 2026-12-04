package com.mindtravel.reduction.plugin.skill

import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource

enum class PromptRole(internal val wire: String) {
    STAFF("staff"), REVIEWER("reviewer")
}

object PromptPack : PromptCatalog {
    private val byId = packagedResources.associateBy { it.id }
    @kotlin.concurrent.Volatile
    private var sourceResolver:((PromptResource)->String?)?=null

    fun useSourceResolver(provider:((PromptResource)->String?)?) { sourceResolver=provider }
    private fun resolve(resource:PromptResource):PromptResource = sourceResolver?.invoke(resource)?.let(resource::withSource) ?: resource
    val definitions: List<PromptResource> get() = packagedResources
    override fun resource(id: String): PromptResource = resolve(requireNotNull(byId[id]) { "Unknown prompt resource: $id" })
    val backgroundHandoff: String get() = resource("handoff/background").body
    // These are the existing Staff-selectable skills, not every resource whose content format is a skill.
    val skills: List<PromptResource> get() = packagedSkillIds.map(::resource)

    fun skill(name: String): PromptResource {
        require("skill/$name" in packagedSkillIds) { "Unknown skill: $name" }
        return resource("skill/$name")
    }

    fun compose(role: PromptRole, selectedSkills: List<String> = emptyList()): List<PromptResource> =
        packagedProfiles.getValue(role.wire).map(::resource) + selectedSkills.distinct().map(::skill)

    override fun assistant(supplement: PromptResource?, canDelegate: Boolean): List<PromptResource> =
        listOfNotNull(resource("workflow/assistant"),supplement,
            resource(if (canDelegate) "workflow/assistant-dialogue" else "workflow/chat"))

    override fun render(parts: List<PromptResource>, separator: String,
               body: (PromptResource) -> String): String =
        parts.joinToString(separator,transform=body)
}
