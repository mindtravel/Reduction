package com.mindtravel.reduction.runtime.workspace

/** Checked access to the bound workspace and its paged file references. */
interface WorkspaceRepository {
    fun current(): WorkspaceAccess
    fun read(path: String, directory: Boolean, checkCurrent: () -> Unit): String
}
