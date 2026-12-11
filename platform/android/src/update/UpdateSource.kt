package com.mindtravel.reduction.platform.android.update

import java.io.File

/** There is no paired computer, or its verified connection just went away. */
class UpdateUnavailable(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The one place an update manifest and its files come from. The only production
 * implementation reads the paired computer directly or through the relay; tests supply a controlled computer.
 */
interface UpdateSource {
    /** True only while a verified, paired computer connection can serve updates. */
    fun available(): Boolean

    /** Null means the computer currently has no update manifest (HTTP 404). */
    fun fetch(): UpdateManifest?

    fun download(manifest: UpdateManifest, destination: File, onProgress: (Int) -> Unit = {}): File =
        downloadFile(manifest.apk, manifest.sha256, destination, onProgress, minBytes = 100_000, expectedSize = manifest.size)

    fun downloadFile(
        name: String,
        expectedSha256: String,
        destination: File,
        onProgress: (Int) -> Unit = {},
        minBytes: Long = 1,
        expectedSize: Long? = null
    ): File
}
