package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.harness.prompts.PromptPack
import org.json.JSONObject

/** Immutable optional skills for the native and remote shells, with the same IDs as read_skill. */
object StaffSkillCatalog {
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
