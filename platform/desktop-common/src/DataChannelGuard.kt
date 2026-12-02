package com.mindtravel.reduction.platform.desktopcommon

import java.io.File
import java.io.IOException
import java.nio.file.Path

const val CHANNEL_ENVIRONMENT_VARIABLE = "REDUCTION_CHANNEL"
const val DATA_DIRECTORY_VARIABLE = "REDUCTION_DATA_DIR"
const val CONFIG_DIRECTORY_VARIABLE = "REDUCTION_CONFIG_DIR"

enum class DataChannel {
    PREVIEW,
    PERSONAL,
}

fun dataChannelFromEnvironment(read: (String) -> String? = System::getenv): DataChannel {
    val value = read(CHANNEL_ENVIRONMENT_VARIABLE)?.trim()
    if (value.isNullOrEmpty()) return DataChannel.PERSONAL
    return when (value.lowercase()) {
        "preview" -> DataChannel.PREVIEW
        "personal", "self", "beta", "stable" -> DataChannel.PERSONAL
        else -> throw IllegalArgumentException(
            "Unknown $CHANNEL_ENVIRONMENT_VARIABLE value '$value'; expected preview, personal, self, beta, or stable.",
        )
    }
}

fun verifyDataDirectories(
    channel: DataChannel,
    dataDir: File,
    configDir: File,
    defaultDataDir: File,
    defaultConfigDir: File,
): Boolean {
    if (channel == DataChannel.PERSONAL) return true
    requireOutsideDefault(DATA_DIRECTORY_VARIABLE, dataDir, defaultDataDir)
    requireOutsideDefault(CONFIG_DIRECTORY_VARIABLE, configDir, defaultConfigDir)
    return true
}

private fun requireOutsideDefault(variable: String, directory: File, defaultDirectory: File) {
    if (!conflicts(directory, defaultDirectory)) return
    throw IllegalStateException(
        "Preview builds must not use the real data location for $variable. " +
            "Rejected path: ${directory.absolutePath}. " +
            "Default real location: ${defaultDirectory.absolutePath}. " +
            "Set $variable to an isolated directory outside the real data location.",
    )
}

private fun conflicts(left: File, right: File): Boolean {
    val a = normalize(left)
    val b = normalize(right)
    return a == b || a.isInside(b) || b.isInside(a)
}

private data class NormalizedPath(val root: String?, val segments: List<String>) {
    fun isInside(other: NormalizedPath): Boolean {
        if (root != other.root) return false
        if (segments.size <= other.segments.size) return false
        return other.segments.indices.all { segments[it] == other.segments[it] }
    }
}

private fun normalize(file: File): NormalizedPath {
    val path = resolved(file)
    val insensitive = File.separatorChar == '\\'
    fun part(value: String) = if (insensitive) value.lowercase() else value
    return NormalizedPath(
        path.root?.let { part(it.toString()) },
        (0 until path.nameCount).map { part(path.getName(it).toString()) },
    )
}

private fun resolved(file: File): Path =
    try {
        file.toPath().toRealPath()
    } catch (_: IOException) {
        try {
            file.canonicalFile.toPath()
        } catch (_: IOException) {
            file.absoluteFile.toPath().normalize()
        }
    }
