package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.platform.DesktopPaths
import java.io.File

abstract class StandardDesktopPaths : DesktopPaths {
    final override val root = File(System.getenv("REDUCTION_ROOT") ?: System.getProperty("user.dir"))
    val defaultConfigDir = defaultDirectory(".config/reduction")
    val defaultDataDir = defaultDirectory(".local/share/reduction")
    final override val configDir = configuredDirectory("REDUCTION_CONFIG_DIR") ?: defaultConfigDir
    final override val dataDir = configuredDirectory("REDUCTION_DATA_DIR") ?: defaultDataDir
    final override val toolsDir by lazy { userDirectory("REDUCTION_TOOLS_DIR", ".local/lib/reduction") }

    final override fun verifyDataChannel(channel: String?) {
        verifyDesktopDataChannel(this, channel)
    }

    final override fun toolDirectory(variable: String, name: String): File =
        configuredDirectory(variable) ?: File(toolsDir, name)

    private fun configuredDirectory(variable: String): File? =
        System.getenv(variable)?.takeIf(String::isNotBlank)?.let(::File)?.also {
            require(it.isAbsolute) { "$variable requires an absolute path" }
        }?.canonicalFile

    private fun userDirectory(variable: String, fallback: String): File =
        configuredDirectory(variable) ?: defaultDirectory(fallback)

    private fun defaultDirectory(fallback: String): File =
        File(System.getProperty("user.home"), fallback).canonicalFile
}

