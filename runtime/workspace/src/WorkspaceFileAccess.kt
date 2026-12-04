package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellBinding

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import java.io.File

/** Resolves and rechecks the bound project directory before a workspace tool can open a file. */
class WorkspaceFileAccess(
    private val localPath: (String) -> File,
    private val project: String,
    root: File,
    private val settings: () -> WorkspaceDirectoryGrants,
    protectedRoots: List<File>
) : WorkspaceFilePolicy {
    private val bound = root.toPath().toRealPath()
    private val protectedPaths = protectedRoots.map { it.canonicalFile.toPath() }

    override fun requireBinding() = requireBinding(settings())

    private fun requireBinding(cfg: WorkspaceDirectoryGrants) {
        val projectGrant = cfg.agentDirectories.singleOrNull { it.projectId == project }
        if (projectGrant == null || localPath(projectGrant.path).toPath().toRealPath() != bound)
            throw ToolProblem("permission", "工作区绑定已变化")
    }

    override fun shellBinding(): WorkspaceShellBinding {
        val before = settings()
        requireBinding(before)
        val access = requireNotNull(WorkspaceAccess.read(project,before,localPath))
        val writable = before.agentDirectories.single { it.projectId == project }.writable
        val prohibited = protectedPaths + access.excluded.map { java.nio.file.Path.of(it) }
        val check = {
            val current = settings()
            requireBinding(current)
            if (WorkspaceAccess.read(project,current,localPath) != access)
                throw ToolProblem("permission", "Shell 运行期间工作区授权已变化，命令已停止")
        }
        return WorkspaceShellBinding(writable, check) { path ->
            path.startsWith(bound) && prohibited.none(path::startsWith)
        }
    }

    override fun requireFile(file: File): File {
        val cfg = settings()
        requireBinding(cfg)
        val resolved = (if (file.isAbsolute) file.toPath() else bound.resolve(file.path)).toRealPath()
        requireFileRange(resolved, cfg)
        return resolved.toFile()
    }

    override fun requireSnapshotFile(file: File) {
        val cfg = settings()
        requireBinding(cfg)
        val path = file.toPath().toAbsolutePath().normalize()
        requireFileRange(path, cfg)
        val current = try { path.toRealPath() } catch (_: java.nio.file.NoSuchFileException) { return }
        if (current != path || !java.nio.file.Files.isReadable(current))
            throw ToolProblem("permission", "当前工作区无权读取该原件")
        requireFileRange(current, cfg)
    }

    private fun requireFileRange(resolved: java.nio.file.Path, cfg: WorkspaceDirectoryGrants) {
        val otherProject = cfg.agentDirectories.any {
            if (it.projectId.isBlank() || it.projectId == project) false else {
                val other = localPath(it.path).canonicalFile.toPath()
                other.startsWith(bound) && resolved.startsWith(other)
            }
        }
        if (!resolved.startsWith(bound) || protectedPaths.any(resolved::startsWith) || otherProject)
            throw ToolProblem("permission", "源文件超出本工作区读取范围")
    }
}
