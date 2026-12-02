package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.platform.DesktopPaths
import java.io.File

abstract class StandardDesktopPaths : DesktopPaths {
    final override val root = File(System.getenv("REDUCTION_ROOT") ?: System.getProperty("user.dir"))
    final override val configDir = userDirectory("REDUCTION_CONFIG_DIR", ".config/reduction")
    final override val dataDir = userDirectory("REDUCTION_DATA_DIR", ".local/share/reduction")
    final override val toolsDir by lazy { userDirectory("REDUCTION_TOOLS_DIR", ".local/lib/reduction") }

    final override fun toolDirectory(variable: String, name: String): File =
        configuredDirectory(variable) ?: File(toolsDir, name)

    private fun configuredDirectory(variable: String): File? =
        System.getenv(variable)?.takeIf(String::isNotBlank)?.let(::File)?.also {
            require(it.isAbsolute) { "$variable requires an absolute path" }
        }?.canonicalFile

    private fun userDirectory(variable: String, fallback: String): File =
        configuredDirectory(variable) ?: File(System.getProperty("user.home"), fallback).canonicalFile
}

