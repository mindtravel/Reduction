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

    /**
     * Task-owned files live beside the hidden data directory, not inside it. A sibling path keeps
     * the same drive and parent as the data directory (so a move is the same-volume rename) while
     * leaving every parent directory readable to the sandbox.
     */
    val workRoot: File = workRootFor(dataRoot)
    val mcpQueriesRoot: File get() = File(workRoot, "mcp-queries")
    private val directory = AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = ID)

    init {
        val parent = dataRoot.parentFile
        if (parent != null) {
            require(workRoot.parentFile == parent && !workRoot.toPath().startsWith(dataRoot.toPath())) {
                "任务工作根必须与数据目录平级"
            }
        }
    }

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
     * The application's own directories, protected as whole roots so a new internal file is hidden
     * without being added here. A task only gets the mounts it needs, such as its draft and
     * read-only inputs, over these roots.
     */
    fun protectedRoots(data: File, config: File, home: File = File(System.getProperty("user.home"))): List<File> {
        val roots = linkedSetOf(
            data.canonicalFile,
            config.canonicalFile,
            File(home.canonicalFile, ".reduction-mcp-accounts"),
        )
        return roots.filterNot { candidate ->
            roots.any { other -> other != candidate && candidate.toPath().startsWith(other.toPath()) }
        }
    }

    companion object {
        const val ID = "beta"

        /**
         * Beside the data directory so a move is a same-volume rename. A data directory without a
         * parent (a drive or filesystem root) has no sibling, so the task work root falls back to
         * the fixed `~/.local/share/reduction-work`; on a filesystem root every path is technically
         * inside it, so the containment check only applies to a data directory with a parent.
         */
        internal fun workRootFor(dataRoot: File): File {
            val parent = dataRoot.parentFile
            if (parent != null) return File(parent, dataRoot.name + "-work").canonicalFile
            return File(File(System.getProperty("user.home") ?: "."), ".local/share/reduction-work").canonicalFile
        }
        private val cardAccess = WorkspaceGrant(personal = false,
            card = setOf("read", "deliver", "edit"), cardNames = null)
    }
}
