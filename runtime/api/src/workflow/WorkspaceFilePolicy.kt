package com.mindtravel.reduction.runtime.api.workflow

import java.io.File
import java.nio.file.Path

/** One authorized folder's stored permission tier. */
enum class WorkspacePermission(val wire: String) {
    READ("read"), WRITE("write"), FULL("full");

    val writable: Boolean get() = this != READ

    companion object {
        fun fromWire(value: String): WorkspacePermission =
            entries.firstOrNull { it.wire == value } ?: throw IllegalArgumentException("未知目录权限：$value")
    }
}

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
    val access: WorkspacePermission,
    val protectGit: Boolean = true,
    val excluded: List<Path> = emptyList(),
    /** The person's workspace name; blank for the harness's own root, which is not a workspace. */
    val name: String = "",
) {
    val writable: Boolean get() = access.writable
}

/** One folder as the sandbox shows it, with the paths that must stay hidden inside it. */
data class ShellWorkspace(
    val mountPath: String,
    val source: Path,
    val access: WorkspacePermission,
    val protectGit: Boolean = true,
    val excluded: List<Path> = emptyList(),
) {
    val writable: Boolean get() = access.writable
}

/** Where one ticket works: its primary workspace plus the others the ticket named. */
data class TicketWorkspaceLayout(val workspace: ShellWorkspace, val also: List<ShellWorkspace>)

/**
 * The one mapping from a ticket's workspaces and the person's authorized folders to sandbox paths.
 * The first named workspace is /workspace; the rest are /workspace-also/<name>. A ticket that named
 * no workspace starts in its own draft and gets no extra mount.
 */
fun ticketWorkspaceLayout(
    workspaces: List<String>,
    authorized: List<WorkspaceShellMount>,
    draft: ShellWorkspace,
): TicketWorkspaceLayout {
    fun mount(name: String): WorkspaceShellMount =
        authorized.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("工作区不存在或未授权：$name")
    fun at(path: String, mount: WorkspaceShellMount) =
        ShellWorkspace(path, mount.path, mount.access, mount.protectGit, mount.excluded)
    require(workspaces.map { it.lowercase() }.toSet().size == workspaces.size) { "工单的工作区重名" }
    val primary = workspaces.firstOrNull()?.let { at("/workspace", mount(it)) } ?: draft
    return TicketWorkspaceLayout(primary, workspaces.drop(1).map { at("/workspace-also/$it", mount(it)) })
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
    val check: () -> Unit,
    /** Every authorized root, the bound root first. */
    val mounts: List<WorkspaceShellMount> = emptyList()
)
