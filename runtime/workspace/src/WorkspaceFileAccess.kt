package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellBinding
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellMount
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory

import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Resolves and rechecks the bound project directory before a workspace tool can open a file. */
class WorkspaceFileAccess(
    private val localPath: (String) -> File,
    private val project: String,
    root: File,
    private val settings: () -> WorkspaceDirectoryGrants,
    protectedRoots: List<File>,
    /**
     * A harness whose bound root lives under an application directory opts in: the bound subtree
     * stays reachable while every protected sibling remains refused. The default keeps the old
     * single-root boundary.
     */
    private val allowBoundOverProtected: Boolean = false,
    /**
     * The directories this session may open by path right now: the ticket's workspaces plus its
     * draft. Evaluated on every check so a workspace the master adds or revokes applies to the next
     * call. There is no default; a caller without a ticket context must name its scope or reach
     * nothing.
     */
    private val roots: () -> List<Pair<Path, Boolean>>,
    /**
     * The person's authorized folders at the time the tool was bound. A change here invalidates the
     * binding; a change to the ticket's own workspace list does not, because that is the live [roots].
     */
    private val bindingRoots: () -> List<Pair<Path, Boolean>> = roots,
    /**
     * Ticket-owned scratch paths (its draft and inputs) that sit under an application directory the
     * protected-root list would otherwise hide. They stay reachable only through the live [roots].
     */
    private val scratchRoots: () -> List<Path> = { emptyList() },
) : WorkspaceFilePolicy {
    private val bound = root.toPath().toRealPath()
    private val protectedPaths = protectedRoots.map { it.canonicalFile.toPath() }
    /** The authorized set seen at construction; any change invalidates the binding. */
    private val authorized: List<Pair<Path, Boolean>> =
        canonical(bindingRoots()).sortedWith(primaryFirst())

    override fun requireBinding() = requireBinding(settings())

    private fun requireBinding(cfg: WorkspaceDirectoryGrants) {
        val projectGrant = cfg.agentDirectories.singleOrNull { it.projectId == project }
        if (projectGrant == null || localPath(projectGrant.path).toPath().toRealPath() != bound)
            throw ToolProblem("permission", "工作区绑定已变化")
        if (canonical(bindingRoots()).sortedWith(primaryFirst()) != authorized)
            throw ToolProblem("permission", "工作区绑定已变化")
    }

    override fun shellBinding(): WorkspaceShellBinding {
        val before = settings()
        requireBinding(before)
        val access = requireNotNull(WorkspaceAccess.read(project,before,localPath))
        val primary = before.agentDirectories.single { it.projectId == project }
        val check = {
            val current = settings()
            requireBinding(current)
            if (WorkspaceAccess.read(project,current,localPath) != access)
                throw ToolProblem("permission", "Shell 运行期间工作区授权已变化，命令已停止")
        }
        return WorkspaceShellBinding(check, mounts(before, primary))
    }

    /** The ticket's live roots the Shell may mount, the bound root first, each with its own exclusions. */
    private fun mounts(cfg: WorkspaceDirectoryGrants, primary: AgentDirectory): List<WorkspaceShellMount> {
        val configured = cfg.agentDirectories.filter { it.path.isNotBlank() }
            .associate { localPath(it.path).canonicalFile.toPath() to it }
        val nested = cfg.agentDirectories.filter { it.projectId.isNotBlank() }
            .map { localPath(it.path).canonicalFile.toPath() }
        return canonical(roots()).sortedWith(primaryFirst()).map { (path, writable) ->
            val excluded = (protectedPaths + nested.filter { it != path && it.startsWith(path) })
                .distinctBy { it.toString() }
            val grant = configured[path]
            val access = when {
                path == bound -> if (primary.writable) primary.access else WorkspacePermission.READ
                !writable -> WorkspacePermission.READ
                grant != null && grant.access != WorkspacePermission.READ -> grant.access
                else -> WorkspacePermission.WRITE
            }
            val protectGit = (grant?.protectGit ?: true) && access != WorkspacePermission.FULL
            WorkspaceShellMount(path, access, protectGit, excluded,
                name = if (path == bound) "" else grant?.projectId.orEmpty())
        }
    }

    override fun requireFile(file: File): File {
        val cfg = settings()
        requireBinding(cfg)
        val resolved = resolve(file).toRealPath()
        requireContaining(resolved, cfg)
        return resolved.toFile()
    }

    override fun requireWritable(file: File): File {
        val cfg = settings()
        requireBinding(cfg)
        val resolved = resolve(file).toRealPath()
        val containing = requireContaining(resolved, cfg)
        if (!containing.second) throw ToolProblem("permission", "该目录只读，不能写入")
        return resolved.toFile()
    }

    override fun requireSnapshotFile(file: File) {
        val cfg = settings()
        requireBinding(cfg)
        val path = file.toPath().toAbsolutePath().normalize()
        requireContaining(path, cfg)
        val current = try { path.toRealPath() } catch (_: java.nio.file.NoSuchFileException) { return }
        if (current != path || !Files.isReadable(current))
            throw ToolProblem("permission", "当前工作区无权读取该原件")
        requireContaining(current, cfg)
    }

    private fun resolve(file: File): Path =
        if (file.isAbsolute) file.toPath() else bound.resolve(file.path)

    /**
     * The most specific authorized root containing [resolved], or null when the path is outside
     * every root, under a protected root, or inside another workspace nested under the chosen root.
     */
    private fun requireContaining(resolved: Path, cfg: WorkspaceDirectoryGrants): Pair<Path, Boolean> {
        val containing = canonical(roots()).filter { resolved.startsWith(it.first) }
            .maxByOrNull { it.first.nameCount }
            ?: throw ToolProblem("permission", "源文件超出本工作区读取范围")
        val scratch = scratchRoots()
        // The live root itself is an allowed mount below a whole protected directory.
        val hole = protectedPaths.any { protectedPath ->
            containing.first != protectedPath && containing.first.startsWith(protectedPath)
        }
        val protectedExempt = hole || allowBoundOverProtected && resolved.startsWith(bound) ||
            scratch.any(resolved::startsWith)
        if (!protectedExempt && protectedPaths.any(resolved::startsWith))
            throw ToolProblem("permission", "源文件超出本工作区读取范围")
        val otherProject = cfg.agentDirectories.any {
            if (it.projectId.isBlank()) false else {
                val other = localPath(it.path).canonicalFile.toPath()
                other != containing.first && other.startsWith(containing.first) && resolved.startsWith(other)
            }
        }
        if (otherProject) throw ToolProblem("permission", "源文件超出本工作区读取范围")
        return containing
    }

    private fun canonical(roots: List<Pair<Path, Boolean>>): List<Pair<Path, Boolean>> =
        roots.map { (path, writable) ->
            val real = try { path.toRealPath() } catch (_: IOException) { path.toAbsolutePath().normalize() }
            real to writable
        }

    private fun primaryFirst(): Comparator<Pair<Path, Boolean>> =
        compareBy<Pair<Path, Boolean>> { if (it.first == bound) 0 else 1 }.thenBy { it.first.toString() }
}
