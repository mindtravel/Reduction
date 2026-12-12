package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import java.io.File

/** The project mount and nested project exclusions observed in one grant snapshot. */
data class WorkspaceAccess(val root: String, val writable: Boolean, val excluded: List<String>) {
    companion object {
        fun read(project: String, settings: WorkspaceDirectoryGrants, localPath: (String) -> File): WorkspaceAccess? {
            val grant = settings.agentDirectories.singleOrNull { it.projectId == project } ?: return null
            val root = localPath(grant.path).canonicalFile.toPath()
            val excluded = settings.agentDirectories.filter { it.projectId.isNotBlank() && it.projectId != project }
                .map { localPath(it.path).canonicalFile.toPath() }
                .filter { it.startsWith(root) }
                .map { it.toString() }.distinct().sorted()
            return WorkspaceAccess(root.toString(), grant.writable, excluded)
        }
    }
}
