package com.mindtravel.reduction.runtime.permissions



/** Directory grants visible to filesystem tools for one settings snapshot. */
interface WorkspaceDirectoryGrants {
    val agentDirectories: List<AgentDirectory>
}

interface WorkspaceRunGrants : WorkspaceDirectoryGrants {
    val pcHost: String
    val pcPort: Int
    val pcUser: String
}

/** Settings read by a workspace ticket when building its model and tool requests. */
interface WorkspaceOfficeSettings : WorkspaceRunGrants {
    val roleModels: com.mindtravel.reduction.runtime.api.settings.RoleModels
    val webSearchEnabled: Boolean
    val calculatorEnabled: Boolean
}

interface AssistantWorkspaceBindings {
    val bindings: List<Pair<AgentDirectory, String>>
}
