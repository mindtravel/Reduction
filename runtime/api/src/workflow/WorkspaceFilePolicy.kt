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
data class WorkspaceShellMount(val path: Path, val writable: Boolean, val excluded: List<Path> = emptyList())

data class WorkspaceShellBinding(
    val writable: Boolean,
    val check: () -> Unit,
    val allowsPath: (Path) -> Boolean,
    /** Every authorized root, the bound root first. Empty keeps the legacy single-root mount. */
    val mounts: List<WorkspaceShellMount> = emptyList()
)
