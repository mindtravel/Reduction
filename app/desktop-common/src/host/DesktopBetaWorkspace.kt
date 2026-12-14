package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * The one internal workspace the desktop task harness adds. It is not written to the person's
 * settings and is hidden from the folder list; the runtime uses it as the primary root while the
 * file tools still see every directory the person authorized.
 */
class DesktopBetaWorkspace(data: File) {
    private val dataRoot = data.canonicalFile
    val stateDirectory: File = File(dataRoot, "native-runtime/superagent-beta")
    val root: File = File(stateDirectory, "workspace")
    private val directory = AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = ID)

    val id get() = ID

    fun effectiveSettings(settings: AppSettings): AppSettings =
        settings.copy(agentDirectories = listOf(directory) +
            settings.agentDirectories.filter { it.projectId != ID })

    fun defaultGrant(project: String, settings: AppSettings): WorkspaceGrant =
        if (project == ID) cardAccess else WorkspaceGrant()

    fun prepare(project: String, settings: AppSettings) {
        if (project != ID) return
        val path = root.toPath()
        Files.createDirectories(path)
        require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
            "内置 beta 工作区目录不可用"
        }
    }

    /** The projects whose runtimes this harness keeps open. */
    fun managedProjects(settings: AppSettings): List<String> = listOf(ID)

    /** The person's saved folders stay visible; the internal workspace never becomes a row. */
    fun listedProjects(settings: AppSettings): List<String> =
        settings.agentDirectories.map { it.projectId }.filter(String::isNotBlank).filter { it != ID }.distinct()

    /**
     * Protect every application-owned path except the internal workspace itself. The workspace
     * lives under the runtime state directory, so the whole data directory cannot be one blanket
     * protected root; its siblings still are.
     */
    fun protectedRoots(data: File, config: File, home: File = File(System.getProperty("user.home"))): List<File> {
        val allowed = root.canonicalFile.toPath()
        val protected = linkedSetOf<File>()
        fun visit(current: File) {
            val target = current.canonicalFile
            if (target.toPath() == allowed) return
            if (!allowed.startsWith(target.toPath()) || target.listFiles() == null) {
                protected += target
                return
            }
            target.listFiles().orEmpty().forEach(::visit)
        }
        visit(data.canonicalFile)
        protected += config.canonicalFile
        protected += File(home.canonicalFile, ".reduction-mcp-accounts")
        return protected.toList()
    }

    companion object {
        const val ID = "beta"
        private val cardAccess = WorkspaceGrant(personal = false,
            card = setOf("read", "deliver", "edit"), cardNames = null)
    }
}
