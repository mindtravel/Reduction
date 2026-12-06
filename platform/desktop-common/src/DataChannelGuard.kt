package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.platform.DesktopPaths
import java.io.File
import java.io.IOException
import java.nio.file.Path

const val CHANNEL_ENVIRONMENT_VARIABLE = "REDUCTION_CHANNEL"
const val DATA_DIRECTORY_VARIABLE = "REDUCTION_DATA_DIR"
const val CONFIG_DIRECTORY_VARIABLE = "REDUCTION_CONFIG_DIR"

/**
 * Selects the Python interpreter desktop hosts run scripts with. The name is shared, but its
 * fallback stays platform-specific: Windows looks for `python.exe` while Linux and WSL look for
 * `python3`, so the two fallbacks are intentionally different and must not be unified.
 */
const val PYTHON_EXECUTABLE_VARIABLE = "REDUCTION_PYTHON"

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

/**
 * Verifies the data channel of an already-resolved platform.
 *
 * A host that only sees [DesktopPaths] can call this without depending on the
 * concrete [StandardDesktopPaths] type. When the concrete type is unavailable
 * the only safe answer for a preview build is to refuse: an unknown platform
 * cannot prove that its data directories are isolated from the real ones.
 */
fun verifyDesktopDataChannel(paths: DesktopPaths): Boolean =
    verifyDesktopDataChannel(paths, System.getenv(CHANNEL_ENVIRONMENT_VARIABLE))

/**
 * Same as [verifyDesktopDataChannel], with [channelValue] standing in for the
 * `REDUCTION_CHANNEL` environment variable. `null` means the channel is unset.
 */
fun verifyDesktopDataChannel(paths: DesktopPaths, channelValue: String?): Boolean {
    val channel = dataChannelFromEnvironment { channelValue }
    if (paths is StandardDesktopPaths) {
        return verifyDataDirectories(
            channel = channel,
            dataDir = paths.dataDir,
            configDir = paths.configDir,
            defaultDataDir = paths.defaultDataDir,
            defaultConfigDir = paths.defaultConfigDir,
        )
    }
    if (channel == DataChannel.PREVIEW) {
        throw IllegalStateException(
            "Preview builds must not run on a platform that cannot confirm its data directories are isolated. " +
                "Rejected data path: ${paths.dataDir.absolutePath}. " +
                "Run the preview build on a platform that reports its default data location.",
        )
    }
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
