package com.mindtravel.reduction.runtime.permissions

import java.io.File

/** Resolve a mounted source using the directory grants at the time of the tool call. */
interface WorkspaceSourceMounts {
    fun folderNames(): List<String>
    fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants): File
}
