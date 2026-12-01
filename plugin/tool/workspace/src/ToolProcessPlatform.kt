package com.mindtravel.reduction.desktop

import java.io.File

/** The operating-system operations needed by the native process tool. */
interface ToolProcessPlatform {
    val windows: Boolean
    fun localPath(path: String): File
    fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String>
}
