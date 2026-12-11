package com.mindtravel.reduction.platform.android.update

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Applies a sealed release to the APK a phone already has, with the app's own patch code. The
 * release tool runs it by name while sealing (dev/release/android_publish.py), with both set:
 *
 *   REDUCTION_RELEASE_FILES   the sealed folder holding manifest.json, the APK and its patch
 *   REDUCTION_INSTALLED_APK   the APK the phone currently has
 *
 * Without them it is skipped: an ordinary test run has no sealed release to check.
 */
class UpdateFlowTest {
    @Test
    fun verifiedReleaseFilesApplyToTheInstalledApk() {
        val mirror = System.getenv("REDUCTION_RELEASE_FILES").orEmpty()
        val installed = File(System.getenv("REDUCTION_INSTALLED_APK").orEmpty())
        assumeTrue(mirror.isNotBlank() && installed.isFile)
        val dir = File(mirror)
        val manifest = UpdateManifest.decode(org.json.JSONObject(File(dir, "manifest.json").readText()))
        val patch = requireNotNull(manifest.patch) { "manifest has no patch" }
        val delta = File(dir, patch.apk)
        val full = File(dir, manifest.apk)
        assertEquals(patch.sha256, UpdateInstaller.sha256(delta))
        assertEquals(manifest.sha256, UpdateInstaller.sha256(full))
        val reconstructed = Files.createTempFile("reduction-sealed-", ".apk").toFile()
        try {
            BsPatch.apply(installed, delta, reconstructed)
            assertEquals(manifest.sha256, UpdateInstaller.sha256(reconstructed))
        } finally {
            reconstructed.delete()
        }
    }
}
