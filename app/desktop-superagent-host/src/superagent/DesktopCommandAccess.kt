package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount
import java.io.File

/**
 * Build the command mounts for one Ticket execution from every authorized root.
 *
 * The Linux supervisor still receives mounts and excluded paths. Windows uses the mounts only
 * to name the real working directory and the writable folders for this command.
 */
fun desktopCommandAccess(
    workspaceMounts: List<WorkspaceCommandMount>,
    executionRoot: File,
    protectedPaths: List<File>,
    stateRoot: File? = null,
    identityRoot: File? = null,
    fullAccess: Boolean = false,
    checkCurrent: () -> Unit,
): WorkspaceCommandAccess {
    val mounts = (workspaceMounts + WorkspaceCommandMount(executionRoot.canonicalFile, true))
        .distinctBy { it.directory.canonicalFile }
    val protected = protectedPaths.map { it.canonicalFile }.distinct()
    // A protected path below a mount is masked inside that mount. A protected ancestor is
    // masked as a whole and the task's own mounts below it are laid back over it.
    val excluded = protected.filter { protectedPath ->
        mounts.any { mount ->
            val directory = mount.directory.canonicalFile.toPath()
            protectedPath.toPath() != directory && protectedPath.toPath().startsWith(directory)
        }
    }
    return WorkspaceCommandAccess(mounts, excluded, stateRoot = stateRoot?.canonicalFile,
        identityRoot = identityRoot?.canonicalFile, fullAccess = fullAccess,
        hiddenRoots = protected, checkCurrent = checkCurrent)
}
