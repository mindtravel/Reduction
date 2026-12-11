package com.mindtravel.reduction.runtime.api.workflow

import java.io.File
import java.nio.file.Path

/** The live directory grant used to open, stage or mount files for a workspace. */
interface WorkspaceFilePolicy {
    fun requireBinding()
    fun requireFile(file: File): File
    /** Resolves a file the caller is about to write; the containing root must be writable. */
    fun requireWritable(file: File): File
    fun requireSnapshotFile(file: File)
    fun shellBinding(): WorkspaceShellBinding
}

/** One authorized directory a Shell can mount, with the paths that must stay hidden inside it. */
data class WorkspaceShellMount(
    val path: Path,
    val writable: Boolean,
    val excluded: List<Path> = emptyList(),
    /** The person's workspace name; blank for the harness's own root, which is not a workspace. */
    val name: String = "",
)

/** One folder as the sandbox shows it, with the paths that must stay hidden inside it. */
data class ShellWorkspace(
    val mountPath: String,
    val source: Path,
    val writable: Boolean,
    val excluded: List<Path> = emptyList(),
)

/** Where one ticket works: its primary workspace plus the others the ticket named. */
data class TicketWorkspaceLayout(val workspace: ShellWorkspace, val also: List<ShellWorkspace>)

/**
 * The one mapping from a ticket's workspaces and the person's authorized folders to sandbox paths.
 * The first named workspace is /workspace; the rest are /workspace-also/<name>. A ticket without a
 * name (or a new ticket that named none) starts in its own draft. `null` is an old ticket that has
 * no workspace record: it keeps working in its draft with every authorized folder beside it.
 */
fun ticketWorkspaceLayout(
    workspaces: List<String>?,
    authorized: List<WorkspaceShellMount>,
    draft: ShellWorkspace,
): TicketWorkspaceLayout {
    fun mount(name: String): WorkspaceShellMount =
        authorized.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("工作区不存在或未授权：$name")
    fun at(path: String, mount: WorkspaceShellMount) =
        ShellWorkspace(path, mount.path, mount.writable, mount.excluded)
    if (workspaces == null) {
        val also = authorized.filter { it.name.isNotBlank() && workspaceNameProblem(it.name) == null }
            .distinctBy { it.name.lowercase() }
            .sortedBy { it.name }
            .map { at("/workspace-also/${it.name}", it) }
        return TicketWorkspaceLayout(draft, also)
    }
    val names = workspaces
    require(names.map { it.lowercase() }.toSet().size == names.size) { "工单的工作区重名" }
    val primary = names.firstOrNull()?.let { at("/workspace", mount(it)) } ?: draft
    return TicketWorkspaceLayout(primary, names.drop(1).map { at("/workspace-also/$it", mount(it)) })
}

/**
 * Why a workspace name cannot be used, or null. A name is one path segment: no separators or
 * control characters, not `.` or `..`, and at most 255 UTF-8 bytes.
 */
fun workspaceNameProblem(name: String): String? = when {
    name.isEmpty() -> "工作区名为空"
    name == "." || name == ".." -> "工作区名不能是 $name"
    name.any { it == '/' || it == '\\' || it.isISOControl() } -> "工作区名不能包含分隔符或控制字符：$name"
    name.toByteArray(Charsets.UTF_8).size > 255 -> "工作区名超过 255 字节：$name"
    else -> null
}

data class WorkspaceShellBinding(
    val writable: Boolean,
    val check: () -> Unit,
    val allowsPath: (Path) -> Boolean,
    /** Every authorized root, the bound root first. Empty keeps the legacy single-root mount. */
    val mounts: List<WorkspaceShellMount> = emptyList()
)
