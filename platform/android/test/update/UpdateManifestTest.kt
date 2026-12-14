package com.mindtravel.reduction.platform.android.update

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.update.UpdateManifest
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateManifestTest {
    @get:Rule val temp = TemporaryFolder()

    private fun pairing(): SealedPersonalExchange.Pairing {
        val phoneId = BlobHash.of("manifest-test-phone".toByteArray()).value
        val desktop = PersonalStore(JdbcLedger(File(temp.root, "desktop.db")))
        val desktopExchange = SealedPersonalExchange(desktop)
        val reply = desktopExchange.pairDirect(JSONObject().put("phone", phoneId).put("library", desktop.libraryId.value))
        return SealedPersonalExchange(PersonalStore(JdbcLedger(File(temp.root, "phone.db"))))
            .saveDirectPairing(reply, desktop.libraryId, phoneId) { true }
    }

    private fun signed(body: JSONObject, pair: SealedPersonalExchange.Pairing): JSONObject {
        val files = JSONArray()
        files.put(JSONObject().put("name", body.getString("apk")).put("size", 100).put("sha256", body.getString("sha256")))
        body.optJSONObject("patch")?.let { patch ->
            files.put(JSONObject().put("name", patch.getString("apk")).put("size", 50).put("sha256", patch.getString("sha256")))
        }
        val result = JSONObject(body.toString()).put("files", files)
        result.put("signature", pair.signManifest(result))
        return result
    }

    private fun manifest() = JSONObject().put("versionCode",119).put("versionName","1.0.88")
        .put("apk","Reduction-v1.0.88.apk").put("sha256","a".repeat(64))

    @Test fun publisherMetadataDoesNotChangeTheAndroidUpdate() {
        val pair = pairing()
        val original = signed(manifest().put("patch", JSONObject().put("fromVersionCode", 118)
            .put("apk", "patch-118-119.bin").put("sha256", "b".repeat(64))), pair)
        val publishedBody = JSONObject(original.toString()).put("channel", "stable")
            .put("manifestUrl", "https://example.org/manifest.json").put("sourceVersion", "c".repeat(64))
            .put("releasePlatforms", JSONArray().put("android"))
        publishedBody.remove("signature")
        val published = signed(publishedBody, pair)
        assertEquals(UpdateManifest.decode(original, pair), UpdateManifest.decode(published, pair))
        val invalid = JSONObject(original.toString()).put("sha256", "invalid")
        assertTrue(runCatching { UpdateManifest.decode(invalid, pair) }.isFailure)
        val tampered = JSONObject(original.toString()).put("versionCode", 120)
        assertTrue(runCatching { UpdateManifest.decode(tampered, pair) }.isFailure)
    }

    @Test fun patchBelongsToExactlyOnePairOfVersions() {
        val pair = pairing()
        val patch = JSONObject().put("fromVersionCode",118).put("apk","patch-118-119.bin").put("sha256","b".repeat(64))
        assertEquals(118,UpdateManifest.decode(signed(manifest().put("patch",patch), pair), pair).patch?.fromVersionCode)
        for (bad in listOf(manifest().put("versionCode","119"), manifest().put("assetsVersion","partial"),
            manifest().put("patch",JSONObject(patch.toString()).put("fromVersionCode",119)), manifest().put("sha256","missing"))) {
            assertTrue(runCatching { UpdateManifest.decode(signed(bad, pair), pair) }.isFailure)
        }
    }
}
