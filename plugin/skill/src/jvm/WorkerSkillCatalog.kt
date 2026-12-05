package com.mindtravel.reduction.plugin.skill

import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.ArchivedPrompt
import com.mindtravel.reduction.runtime.api.workflow.RunPrompts
import org.json.JSONObject

/** Immutable optional skills for the native and remote shells, with the same IDs as read_skill. */
object WorkerSkillCatalog {
    val json: String get() {
        return JSONObject().apply {
            for (skill in PromptPack.skills) put(skill.id.removePrefix("skill/"),
                JSONObject().put("reference", skill.reference).put("description", skill.description)
                    .put("body", skill.body))
        }.toString()
    }

    fun instructions(path: String): String = buildString {
        append(PromptPack.resource("workflow/staff-skills").body.replace("{{catalog}}",path))
        for (skill in PromptPack.skills) append("\n${skill.id.removePrefix("skill/")} · ${skill.description}")
    }
}

/** Snapshots the same resolved skill inventory that is advertised to the worker shell. */
fun PromptPack.archive(parts: List<PromptResource>): RunPrompts {
    fun freeze(part: PromptResource) = ArchivedPrompt(part.reference, part.source)
    return RunPrompts(parts.map(::freeze), if (parts.isEmpty()) emptyList() else skills.map(::freeze))
}
