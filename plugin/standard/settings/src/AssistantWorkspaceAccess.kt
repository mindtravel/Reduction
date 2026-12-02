package com.mindtravel.reduction.plugin.standard.settings

import com.mindtravel.reduction.runtime.config.AppSettings

import com.mindtravel.reduction.runtime.permissions.AgentDirectory

import org.json.JSONArray

/** Both Assistant clients use the same live desktop bindings, including remounts and revocations. */
data class AssistantWorkspaceAccess(
    val read: Boolean,
    val write: Boolean,
    override val bindings: List<Pair<AgentDirectory, String>>
) : com.mindtravel.reduction.runtime.permissions.AssistantWorkspaceBindings {
    fun applyTo(settings: AppSettings) = settings.copy(agentDirectories = bindings.map { it.first })

    fun version() = JSONArray(listOf(read, write, JSONArray(bindings.map { (directory, scope) ->
        JSONArray(listOf(directory.projectId, scope, directory.writable))
    })))

    companion object {
        fun resolve(settings: AppSettings, scopeOf: (String) -> String): AssistantWorkspaceAccess {
            val bindings = settings.agentDirectories.filter { it.projectId.isNotBlank() }.sortedBy { it.projectId }
                .mapNotNull { grant -> scopeOf(grant.projectId).takeIf(String::isNotBlank)?.let { grant to it } }
            return AssistantWorkspaceAccess(bindings.isNotEmpty(), bindings.any { it.first.writable }, bindings)
        }
    }
}
