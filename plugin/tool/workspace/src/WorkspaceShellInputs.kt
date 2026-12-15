package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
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
    /** The ticket's workspace names; empty means the ticket named none. */
    private val workspaces: () -> List<String> = { emptyList() },
) {
    /** One additional authorized root at its real path with its own boundary. */
    data class Mount(
        val path: String,
        val source: Path,
        val access: WorkspacePermission,
        val protectGit: Boolean,
        val excluded: JSONArray,
    ) {
        val writable: Boolean get() = access.writable
    }

    data class Access(
        val root: Path,
        val access: WorkspacePermission,
        val protectGit: Boolean,
        val excluded: JSONArray,
        val additional: List<Mount> = emptyList(),
        val check: () -> Unit
    ) {
        val writable: Boolean get() = access.writable
    }

    private val inputs by lazy { originals.inputReferences(ticket) }

    /**
     * The ticket's primary workspace is its real folder, writable when that folder is; a ticket
     * with no workspace works in its own draft. The other named workspaces are their real folders,
     * each read-only or read-write by its own grant. What comes with a ticket is extra read-only
     * material in the task's input directory.
     */
    fun access(checkAccess: () -> Unit): Access {
        checkAccess()
        val binding = policy.shellBinding()
        val checkBinding = binding.check
        val check = { checkAccess(); checkBinding() }
        val draftMount = ShellWorkspace(real(draft), WorkspacePermission.WRITE, protectGit = true)
        val layout = ticketWorkspaceLayout(workspaces(), binding.mounts, draftMount)
        // An authorized folder is handed over whole, as Codex and Claude Code do: nothing inside it is
        // walked or picked over, so a command starts as fast in a large checkout as in an empty folder.
        // What stays hidden is the short list the host already knows: the application's own private
        // folders and a nested workspace that carries its own grant.
        fun hidden(workspace: ShellWorkspace) = JSONArray(workspace.excluded.filter { it.startsWith(workspace.source) }
            .filter { Files.exists(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
            .map { JSONObject().put("path", workspace.source.relativize(it).joinToString("/"))
                .put("directory", Files.isDirectory(it, java.nio.file.LinkOption.NOFOLLOW_LINKS)) })
        val primary = layout.workspace
        val additional = layout.also.map { workspace ->
            Mount(workspace.source.toString(), workspace.source, workspace.access, workspace.protectGit, hidden(workspace))
        }
        return Access(primary.source, primary.access, primary.protectGit, hidden(primary), additional, check)
    }

    fun copyTo(destination: Path, checkAccess: () -> Unit) {
        val pages = WorkspaceSourcePages(draft, policy::requireFile, checkAccess)
        val base = destination.toAbsolutePath().normalize()
        val targets = mutableSetOf<Path>()
        fun targetFor(ref: TaskOriginals.Ref): Path {
            val target = base.resolve(ref.path).normalize()
            require(target.startsWith(base)) { "随单附件路径无效" }
            require(targets.add(target)) { "随单附件与项目输入路径冲突" }
            return target
        }
        for (ref in inputs.filter { it.source == "workspace" }) {
            checkAccess()
            val original = pages.snapshotPath(ref.path, artifact = false)
            policy.requireSnapshotFile(original.toFile())
            val target = targetFor(ref)
            Files.createDirectories(target.parent)
            originals.copyInput(ref, target)
            policy.requireSnapshotFile(original.toFile())
        }
        for (ref in inputs.filter { it.source == "chat_attachment" }) {
            checkAccess()
            policy.requireBinding()
            val target = targetFor(ref)
            Files.createDirectories(target.parent)
            originals.copyInput(ref,target)
            checkAccess()
            policy.requireBinding()
        }
        checkAccess()
    }

    private fun real(file: File): Path =
        runCatching { file.toPath().toRealPath() }.getOrElse { file.toPath().toAbsolutePath().normalize() }
}
