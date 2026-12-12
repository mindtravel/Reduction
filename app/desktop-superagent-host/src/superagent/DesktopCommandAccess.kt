package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount
import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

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
    stateRoot: File? = null,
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
    return WorkspaceCommandAccess(mounts, excluded, stagingRoot = staging, stateRoot = stateRoot?.canonicalFile,
        identityRoot = identityRoot?.canonicalFile, checkCurrent = checkCurrent)
}

/**
 * Withdraw the grants and profiles the saved settings no longer authorize. The launcher's
 * manifests remain the only record of what was granted; this hands it the current settings
 * and it deletes or downgrades what no longer belongs there. One process, one frame.
 */
internal fun reconcileWindowsWorkspaceGrants(
    platform: CompanyPlatform,
    stateRoot: File,
    authorized: List<WorkspaceAccess>,
    protectedPaths: List<File>,
) {
    require(platform.windows) { "Windows workspace reconciliation requires Windows" }
    val roots = JSONArray(authorized.map { access ->
        JSONObject().put("path", access.root).put("writable", access.writable)
            .put("excluded", JSONArray(access.excluded))
    })
    val private = JSONArray(protectedPaths.map { it.canonicalPath }.distinct())
    val frame = JSONObject().put("reconcile", JSONObject()
        .put("stateRoot", stateRoot.canonicalPath).put("roots", roots).put("private", private))
    val process = platform.workspaceSupervisor().start()
    try {
        val error = StringBuilder()
        val drain = Thread({
            runCatching {
                process.errorStream.bufferedReader(UTF_8).use { reader -> error.append(reader.readText()) }
            }
        }, "workspace-reconcile-stderr").apply { isDaemon = true; start() }
        process.outputStream.bufferedWriter(UTF_8).use { writer ->
            writer.write(frame.toString()); writer.newLine()
        }
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly(); process.waitFor()
            throw IllegalStateException("Windows workspace reconciliation timed out")
        }
        drain.join(2000)
        if (process.exitValue() != 0) {
            throw IllegalStateException("Windows workspace reconciliation failed: " + error.toString().trim())
        }
        runCatching { process.inputStream.readBytes() }
    } finally {
        if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
    }
}
