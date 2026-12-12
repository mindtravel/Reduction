package com.mindtravel.reduction.runtime.api.workflow

import java.io.File
import java.nio.file.Path

/** The live directory grant used to open, stage or mount files for a workspace. */
interface WorkspaceFilePolicy {
    fun requireBinding()
    fun requireFile(file: File): File
    fun requireSnapshotFile(file: File)
    fun shellBinding(): WorkspaceShellBinding
}

data class WorkspaceShellBinding(val writable: Boolean, val check: () -> Unit, val allowsPath: (Path) -> Boolean)
