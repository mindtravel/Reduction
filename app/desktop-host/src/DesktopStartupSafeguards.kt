package com.mindtravel.reduction.app.desktophost

import com.mindtravel.reduction.data.storage.LibrarySnapshots
import com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE
import com.mindtravel.reduction.runtime.platform.DesktopPaths
import java.io.File
import java.nio.file.Files

private const val CHANNEL_ENVIRONMENT_VARIABLE = "REDUCTION_CHANNEL"

private object DesktopStartupSafeguards

/** Refuses a preview build whose paths point at the real data location. The platform decides. */
internal fun verifyDesktopChannel(
    paths: DesktopPaths,
    channel: String? = System.getenv(CHANNEL_ENVIRONMENT_VARIABLE),
) = paths.verifyDataChannel(channel)

/** The build identifier packaged with the desktop host; "unknown" in a bare development run. */
internal fun desktopBuildVersion(): String =
    DesktopStartupSafeguards::class.java.getResourceAsStream("/reduction-source-version.txt")
        ?.bufferedReader()?.use { it.readText().trim() }
        ?.takeIf(String::isNotEmpty)
        ?: "unknown"

/** The product version shown in the app's about row; quick previews carry a -preview marker. */
internal fun desktopDisplayVersion(): String =
    DesktopStartupSafeguards::class.java.getResourceAsStream("/reduction-app-version.txt")
        ?.bufferedReader()?.use { it.readText().trim() }
        ?.takeIf(String::isNotEmpty)
        ?: "unknown"

/**
 * Snapshots the personal library before this process opens it.
 *
 * Does nothing when the library does not exist yet. A failure is reported to
 * the caller, which stops startup instead of opening an unbacked library.
 */
internal fun snapshotPersonalLibraryBeforeOpen(
    dataDir: File,
    version: String,
    out: (String) -> Unit = ::println,
): LibrarySnapshots.Result? {
    val database = File(dataDir, PERSONAL_LIBRARY_FILE)
    if (!Files.exists(database.toPath())) return null
    val directory = File(dataDir, "personal-library-snapshots")
    val result = LibrarySnapshots(database.toPath(), directory.toPath()).beforeOpen(version)
    if (result is LibrarySnapshots.Result.Created) {
        val snapshot = result.snapshot
        val from = if (snapshot.version == version) "首次运行" else snapshot.version
        out("资料库升级快照：$from → $version，位置：${snapshot.directory}")
    }
    return result
}
