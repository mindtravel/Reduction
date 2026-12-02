package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.runtime.permissions.grants.AgentDirectory

/** Directory grants visible to filesystem tools for one settings snapshot. */
interface WorkspaceDirectoryGrants {
    val agentDirectories: List<AgentDirectory>
}

/** Installed Staff access switches governing a native execution lease. */
interface OpenCodeSettings : WorkspaceDirectoryGrants {
    val opencodeSessionId: String
}

interface StaffRunGrants : WorkspaceDirectoryGrants {
    val pcHost: String
    val pcPort: Int
    val pcUser: String
    val opencodeEnabled: Boolean
    val opencodeWriteEnabled: Boolean
}

/** Settings read by a workspace ticket when building its model and tool requests. */
interface WorkspaceOfficeSettings : StaffRunGrants {
    val roleModels: com.mindtravel.reduction.core.model.settings.RoleModels
    val webSearchEnabled: Boolean
    val calculatorEnabled: Boolean
}

interface AssistantWorkspaceBindings {
    val bindings: List<Pair<AgentDirectory, String>>
}
