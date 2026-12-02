package com.mindtravel.reduction.platform.android.hardware.update

import com.mindtravel.reduction.platform.android.update.UpdateManifest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManifestTest {
    private fun manifest() = JSONObject().put("versionCode",119).put("versionName","1.0.88")
        .put("apk","Reduction-v1.0.88.apk").put("sha256","a".repeat(64))
    @Test fun publisherMetadataDoesNotChangeTheAndroidUpdate() {
        val original = manifest().put("patch", JSONObject().put("fromVersionCode", 118)
            .put("apk", "patch-118-119.bin").put("sha256", "b".repeat(64)))
        val published = JSONObject(original.toString()).put("channel", "stable")
            .put("manifestUrl", "https://example.org/manifest.json").put("sourceVersion", "c".repeat(64))
            .put("releasePlatforms", org.json.JSONArray().put("android"))
        assertEquals(UpdateManifest.decode(original), UpdateManifest.decode(published))
        assertTrue(runCatching { UpdateManifest.decode(published.put("sha256", "invalid")) }.isFailure)
    }

    @Test fun patchBelongsToExactlyOnePairOfVersions() {
        val patch = JSONObject().put("fromVersionCode",118).put("apk","patch-118-119.bin").put("sha256","b".repeat(64))
        assertEquals(118,UpdateManifest.decode(manifest().put("patch",patch)).patch?.fromVersionCode)
        for (bad in listOf(manifest().put("versionCode","119"), manifest().put("assetsVersion","partial"),
            manifest().put("patch",patch.put("fromVersionCode",119)), manifest().put("sha256","missing"))) {
            assertTrue(runCatching { UpdateManifest.decode(bad) }.isFailure)
        }
    }
}
