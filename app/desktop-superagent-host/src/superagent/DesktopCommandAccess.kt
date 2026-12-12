package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount
import java.io.File

/**
 * Build the native command grant for one Ticket execution from every authorized root.
 *
 * The beta harness mounts each authorized folder with its own writable flag, so a person who
 * authorized a home directory, a drive root or an application directory also authorizes the
 * locations the harness itself uses. The private staging directory therefore has to be carved
 * out of the mounts that contain it; otherwise the launcher refuses to run any command.
 */
fun desktopCommandAccess(
    workspaceMounts: List<WorkspaceCommandMount>,
    executionRoot: File,
    protectedPaths: List<File>,
    stagingRoot: File?,
    identityRoot: File? = null,
    checkCurrent: () -> Unit,
): WorkspaceCommandAccess {
    val staging = stagingRoot?.canonicalFile
    val mounts = (workspaceMounts + WorkspaceCommandMount(executionRoot.canonicalFile, true))
        .distinctBy { it.directory.canonicalFile }
    val protected = (protectedPaths + listOfNotNull(staging)).map { it.canonicalFile }.distinct()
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
    return WorkspaceCommandAccess(mounts, excluded, stagingRoot = staging,
        identityRoot = identityRoot?.canonicalFile, checkCurrent = checkCurrent)
}
