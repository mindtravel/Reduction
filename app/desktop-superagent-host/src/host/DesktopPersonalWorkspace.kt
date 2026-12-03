package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The built-in mount is local to the desktop profile and independent of user directory settings. */
internal class DesktopPersonalWorkspace(data: File) {
    private val dataRoot = data.canonicalFile
    private val root = File(dataRoot.parentFile, dataRoot.name + "-personal-workspace")
    private val directory = AgentDirectory(root.path, writable = true, projectId = ID)

    fun effectiveSettings(settings: AppSettings): AppSettings =
        if (settings.agentDirectories.any { it.projectId == ID }) settings
        else settings.copy(agentDirectories = listOf(directory) + settings.agentDirectories)

    fun defaultGrant(project: String, settings: AppSettings): WorkspaceGrant =
        if (project == ID && settings.agentDirectories.none { it.projectId == ID }) cardAccess
        else WorkspaceGrant()

    fun prepare(project: String, settings: AppSettings) {
        if (project != ID || settings.agentDirectories.any { it.projectId == ID }) return
        val path = root.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(path) } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
            "内置 personal 工作区目录不可用"
        }
    }

    companion object {
        const val ID = "personal"
        private val cardAccess = WorkspaceGrant(personal = true, usePersonalCards = true,
            card = setOf("read", "edit", "deliver"))
    }
}
