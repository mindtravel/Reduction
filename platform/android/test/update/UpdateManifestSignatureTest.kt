package com.mindtravel.reduction.platform.android.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManifestSignatureTest {
    private val key = ByteArray(32) { it.toByte() }
    private val manifest = JSONObject()
        .put("b", 2)
        .put("a", JSONObject().put("d", "x").put("c", true))
        .put("list", JSONArray().put(1).put("y"))

    @Test fun canonicalJsonSortsKeysAndKeepsArrayOrder() {
        assertEquals("""{"a":{"c":true,"d":"x"},"b":2,"list":[1,"y"]}""", UpdateManifestSignature.canonical(manifest))
    }

    @Test fun signatureMatchesThePublishedContractVector() {
        val expected = "5451f76e7183e13ce45e7322e503356cef4df1a196294c0f8f3359dbcf40a5a7"
        assertEquals(expected, UpdateManifestSignature.sign(key, manifest))
        assertTrue(UpdateManifestSignature.verify(key, manifest, expected))
        val tampered = JSONObject(manifest.toString()).put("b", 3)
        assertFalse(UpdateManifestSignature.verify(key, tampered, expected))
        assertFalse(UpdateManifestSignature.verify(key, manifest, "0".repeat(64)))
    }
}
