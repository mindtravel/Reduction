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
    val holes = protected.filter { protectedPath ->
        mounts.any { protectedPath.toPath().startsWith(it.directory.canonicalFile.toPath()) }
    }
    // A mount may be dropped from the holes only when it is the mount itself. A protected
    // ancestor would hide the mount and the rest of its siblings, so fail closed rather than
    // exposing them through the broader mount.
    val ancestor = holes.firstOrNull { hole ->
        mounts.any { mount ->
            val directory = mount.directory.canonicalFile.toPath()
            directory != hole.toPath() && directory.startsWith(hole.toPath())
        }
    }
    require(ancestor == null) { "Command mount is inside a protected directory: $ancestor" }
    val excluded = holes.filterNot { hole ->
        mounts.any { it.directory.canonicalFile.toPath() == hole.toPath() }
    }
    return WorkspaceCommandAccess(mounts, excluded, stateRoot = stateRoot?.canonicalFile,
        identityRoot = identityRoot?.canonicalFile, fullAccess = fullAccess,
        hiddenRoots = protected, checkCurrent = checkCurrent)
}
