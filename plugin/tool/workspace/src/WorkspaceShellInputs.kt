package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.ShellWorkspace
import com.mindtravel.reduction.runtime.api.workflow.ticketWorkspaceLayout

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Materializes only the ticket's eligible sources before the sandbox can open them. */
class WorkspaceShellInputs(
    private val draft: File,
    private val policy: WorkspaceFilePolicy,
    private val originals: TaskOriginals,
    private val ticket: JSONObject,
    /** The ticket's workspace names; null is an old ticket without a record, empty means none named. */
    private val workspaces: () -> List<String>? = { null },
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
     * The ticket's primary workspace is /workspace, writable when that folder is; a ticket with no
     * workspace works in its own draft. The other named workspaces are /workspace-also/<name>, each
     * read-only or read-write by its own grant. What comes with a ticket is extra material under /input.
     */
    fun access(checkAccess: () -> Unit): Access {
        checkAccess()
        val binding = policy.shellBinding()
        val checkBinding = binding.check
        val check = { checkAccess(); checkBinding() }
        val draftMount = ShellWorkspace("/workspace", real(draft), true)
        val layout = ticketWorkspaceLayout(workspaces(), binding.mounts, draftMount)
        fun allows(workspace: ShellWorkspace, path: Path): Boolean =
            path.startsWith(workspace.source) && workspace.excluded.none(path::startsWith)
        val primary = layout.workspace
        val pages = WorkspaceSourcePages(primary.source.toFile(), policy::requireFile, check)
        val additional = layout.also.map { workspace ->
            val mountPages = WorkspaceSourcePages(workspace.source.toFile(), policy::requireFile, check)
            Mount(workspace.mountPath, workspace.source, workspace.writable,
                mountPages.shellExclusions { path -> allows(workspace, path) })
        }
        return Access(primary.source, primary.writable, pages.shellExclusions { path -> allows(primary, path) },
            additional, check)
    }

    fun description() = JSONObject().put("path","/workspace").put("writable",
        ticketWorkspaceLayout(workspaces(), policy.shellBinding().mounts,
            ShellWorkspace("/workspace", real(draft), true)).workspace.writable)

    fun copyTo(destination: Path, checkAccess: () -> Unit) {
        val pages = WorkspaceSourcePages(draft, policy::requireFile, checkAccess)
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

    private fun real(file: File): Path =
        runCatching { file.toPath().toRealPath() }.getOrElse { file.toPath().toAbsolutePath().normalize() }
}
