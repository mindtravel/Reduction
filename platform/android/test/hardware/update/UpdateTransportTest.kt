package com.mindtravel.reduction.platform.android.hardware.update

import com.mindtravel.reduction.platform.android.update.UpdateClient
import com.mindtravel.reduction.runtime.api.ApiException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class UpdateTransportTest {
    @get:Rule val temp = TemporaryFolder()
    private val manifest = "https://updates.example.org/Reduction/manifest.json"
    private val bytes = "verified fixture".toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val requests = mutableListOf<String>()
    private fun client(reply: (Request) -> Response): UpdateClient =
        UpdateClient(OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request().url.toString()
            reply(chain.request())
        }.build())
    private fun response(request: Request, redirect: String? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (redirect == null) 200 else 302).message("fixture").body(bytes.toResponseBody())
            .apply { if (redirect != null) header("Location", redirect) }.build()

    @Test fun cleartextManifestAndResourcesNeverReachTransport() {
        val client = client { response(it) }
        val file = temp.root.resolve("payload")
        assertThrows(ApiException::class.java) { client.fetch("http://localhost/manifest.json") }
        assertThrows(ApiException::class.java) { client.downloadFile(manifest, "http://update.test/pack.zip", digest, file) }
        assertTrue(requests.isEmpty())
    }

    @Test fun cleartextRedirectIsRejectedBeforeAnySecondRequest() {
        val client = client { response(it, "http://example.org/update.apk") }
        assertThrows(ApiException::class.java) { client.fetch(manifest) }
        assertThrows(ApiException::class.java) { client.downloadFile(manifest, "patch.bin", digest, temp.root.resolve("patch")) }
        assertEquals(listOf(manifest, "https://updates.example.org/Reduction/patch.bin"), requests)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun httpsRedirectAndValidDigestPublishOnlyVerifiedBytes() {
        val client = client { if (it.url.encodedPath.endsWith("pack.zip")) response(it, "/cdn/payload") else response(it) }
        val file = temp.root.resolve("pack")
        client.downloadFile(manifest, "pack.zip", digest.uppercase(), file)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(2, requests.size)
    }

    @Test fun mandatoryDigestAndIntegrityFailurePreserveExistingFile() {
        val client = client { response(it) }
        val saved = temp.newFile("existing").apply { writeText("old") }
        for (bad in listOf("", "abc")) {
            assertThrows(ApiException::class.java) { client.downloadFile(manifest, "file", bad, saved) }
        }
        assertTrue(requests.isEmpty())
        assertThrows(ApiException::class.java) { client.downloadFile(manifest, "file", "0".repeat(64), saved) }
        assertEquals("old", saved.readText())
        assertEquals(listOf("existing"), temp.root.list()!!.toList())
    }
}
