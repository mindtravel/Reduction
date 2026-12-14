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
        val raw = org.json.JSONObject(File(dir, "manifest.json").readText())
        val apk = raw.getString("apk")
        val apkSha = raw.getString("sha256")
        val patchRow = raw.getJSONObject("patch")
        val patch = UpdatePatch(patchRow.getInt("fromVersionCode"), patchRow.getString("apk"), patchRow.getString("sha256"))
        val delta = File(dir, patch.apk)
        val full = File(dir, apk)
        assertEquals(patch.sha256, UpdateInstaller.sha256(delta))
        assertEquals(apkSha, UpdateInstaller.sha256(full))
        val reconstructed = Files.createTempFile("reduction-sealed-", ".apk").toFile()
        try {
            BsPatch.apply(installed, delta, reconstructed)
            assertEquals(apkSha, UpdateInstaller.sha256(reconstructed))
        } finally {
            reconstructed.delete()
        }
    }
}
