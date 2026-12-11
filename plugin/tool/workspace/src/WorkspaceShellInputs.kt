package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellMount

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** One authorized root as the Shell names it: the bound root is /workspace, the rest are numbered. */
data class ShellRoot(val mountPath: String, val source: Path, val writable: Boolean)

/**
 * The one mapping from an authorized root to its Shell path. The bound root stays /workspace;
 * the other roots follow as /workspace-roots/0, /1, ... in path order, so the Shell mounts and the
 * environment facts a worker reads name the same folder by the same path.
 */
fun additionalShellRoots(mounts: List<WorkspaceShellMount>, primary: Path): List<ShellRoot> =
    mounts.filter { it.path != primary }.sortedBy { it.path.toString() }.mapIndexed { index, mount ->
        ShellRoot("/workspace-roots/$index", mount.path, mount.writable)
    }

/** Materializes only the ticket's eligible sources before the sandbox can open them. */
class WorkspaceShellInputs(
    private val root: File,
    private val policy: WorkspaceFilePolicy,
    private val originals: TaskOriginals,
    private val ticket: JSONObject
) {
    /** One additional authorized root, mounted at its own namespace path with its own boundary. */
    data class Mount(val path: String, val source: Path, val writable: Boolean, val excluded: JSONArray)

    data class Access(
        val root: Path,
        val writable: Boolean,
        val excluded: JSONArray,
        val additional: List<Mount> = emptyList(),
        val check: () -> Unit
    ) {
        fun description() = JSONObject().put("path","/workspace").put("writable",writable)
    }

    private val inputs by lazy { originals.inputReferences(ticket) }

    /**
     * The workspace folder is always the user's folder, writable when the workspace is. What comes
     * with a ticket (request attachments, files sent with the message) is extra material under /input.
     * Every additional authorized root is mounted read-only or read-write by its own grant.
     */
    fun access(checkAccess: () -> Unit): Access {
        checkAccess()
        val binding = policy.shellBinding()
        val writable = binding.writable
        val checkBinding = binding.check
        val allowsPath = binding.allowsPath
        val check = { checkAccess(); checkBinding() }
        val pages = WorkspaceSourcePages(root, policy::requireFile, check)
        val primary = root.toPath().toRealPath()
        // WorkspaceShellBinding.mounts carries every authorized root; the bound root stays primary.
        val additional = additionalShellRoots(binding.mounts, primary).map { root ->
            val mount = binding.mounts.first { it.path == root.source }
            val mountPages = WorkspaceSourcePages(root.source.toFile(), policy::requireFile, check)
            val mountAllows: (Path) -> Boolean =
                { path -> path.startsWith(root.source) && mount.excluded.none(path::startsWith) }
            Mount(root.mountPath, root.source, root.writable, mountPages.shellExclusions(mountAllows))
        }
        return Access(primary, writable, pages.shellExclusions(allowsPath), additional, check)
    }

    fun description() = JSONObject().put("path","/workspace").put("writable",policy.shellBinding().writable)

    fun copyTo(destination: Path, checkAccess: () -> Unit) {
        val pages = WorkspaceSourcePages(root, policy::requireFile, checkAccess)
        for (ref in inputs.filter { it.source == "workspace" }) {
            checkAccess()
            val original = pages.snapshotPath(ref.path, artifact = false)
            policy.requireSnapshotFile(original.toFile())
            val target = destination.resolve(ref.path)
            Files.createDirectories(target.parent)
            originals.copyInput(ref, target)
            policy.requireSnapshotFile(original.toFile())
        }
        for (ref in inputs.filter { it.source == "chat_attachment" }) {
            checkAccess()
            policy.requireBinding()
            val target = destination.resolve(ref.path).normalize()
            require(target.startsWith(destination.normalize())) { "随单附件路径无效" }
            Files.createDirectories(target.parent)
            // Input snapshots must not overwrite an identically named project file.
            require(!Files.exists(target,java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "随单附件与项目输入路径冲突" }
            originals.copyInput(ref,target)
            checkAccess()
            policy.requireBinding()
        }
        checkAccess()
    }

}
