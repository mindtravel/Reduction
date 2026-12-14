package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import java.io.File

/** The project mount and nested project exclusions observed in one grant snapshot. */
data class WorkspaceAccess(
    val root: String,
    val access: WorkspacePermission,
    val excluded: List<String>,
    val protectGit: Boolean = true,
) {
    val writable: Boolean get() = access.writable
    val fullAccess: Boolean get() = access == WorkspacePermission.FULL

    companion object {
        fun read(project: String, settings: WorkspaceDirectoryGrants, localPath: (String) -> File): WorkspaceAccess? {
            val grant = settings.agentDirectories.singleOrNull { it.projectId == project } ?: return null
            val root = localPath(grant.path).canonicalFile.toPath()
            val excluded = settings.agentDirectories.filter { it.projectId.isNotBlank() && it.projectId != project }
                .map { localPath(it.path).canonicalFile.toPath() }
                .filter { it.startsWith(root) }
                .map { it.toString() }.distinct().sorted()
            return WorkspaceAccess(root.toString(), grant.access, excluded, grant.protectGit)
        }

        /**
         * Every authorized directory in one snapshot, each with its own writable flag. The
         * other authorized directories nested under a root stay excluded from that root, the
         * same boundary the Shell applies to its mounts.
         */
        fun readAll(settings: WorkspaceDirectoryGrants, localPath: (String) -> File): List<WorkspaceAccess> {
            val roots = settings.agentDirectories.filter { it.path.isNotBlank() }
                .map { it to localPath(it.path).canonicalFile.toPath() }
                .distinctBy { it.second.toString() }
            val nested = settings.agentDirectories.filter { it.projectId.isNotBlank() }
                .map { localPath(it.path).canonicalFile.toPath() }
            return roots.map { (grant, root) ->
                val excluded = nested.filter { it != root && it.startsWith(root) }
                    .map { it.toString() }.distinct().sorted()
                WorkspaceAccess(root.toString(), grant.access, excluded, grant.protectGit)
            }.sortedBy { it.root }
        }
    }
}
