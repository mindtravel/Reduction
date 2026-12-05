package com.mindtravel.reduction.runtime.api.workflow

/** Exact prompt sources and selectable skills bound when the host creates a worker run. */
data class ArchivedPrompt(val reference: String, val source: String)
class RunPrompts(parts: List<ArchivedPrompt> = emptyList(), skills: List<ArchivedPrompt> = emptyList()) {
    val parts = parts.toList()
    val skills = skills.toList()
    init { require(this.parts.isNotEmpty() || this.skills.isEmpty()) }
}
