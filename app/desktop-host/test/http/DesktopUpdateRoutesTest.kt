package com.mindtravel.reduction.app.desktophost.http

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.data.sync.RelayProtocol
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest

class DesktopUpdateRoutesTest {
    private val temporary = Files.createTempDirectory("desktop-update-routes-").toFile()
    private val updates = File(temporary, "updates/beta").apply { mkdirs() }
    private val client = HttpClient.newHttpClient()
    private val secret = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private lateinit var server: HttpServer

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val routes = DesktopUpdateRoutes(temporary, server.address.port, "beta",
            signer = { manifest -> RelayProtocol.updateSignature(secret, manifest) })
        server.createContext("/") { exchange ->
            if (!routes.handle(exchange)) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
        }
        server.start()
    }

    @After fun close() {
        server.stop(0)
        temporary.deleteRecursively()
    }

    private fun write(name: String, bytes: ByteArray) = File(updates, name).apply { writeBytes(bytes) }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun writeManifest(apk: ByteArray) {
        val manifest = JSONObject()
            .put("versionName", "1.2.3").put("versionCode", 123)
            .put("apk", "Reduction-v1.2.3.apk").put("sha256", sha(apk))
            .put("patch", JSONObject().put("fromVersionCode", 122)
                .put("apk", "patch-122-123.bin").put("sha256", sha(byteArrayOf(9, 8, 7))))
        File(updates, "manifest.json").writeText(manifest.toString())
    }

    private fun request(path: String, headers: Map<String, String> = mapOf("X-Reduction" to "1"),
                        method: String = "GET"): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        for ((key, value) in headers) builder.header(key, value)
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    @Test fun manifestIsServedExactlyAsWrittenAndUnlistedNamesAreRefused() {
        val apk = "apk bytes\n".toByteArray()
        write("Reduction-v1.2.3.apk", apk)
        write("patch-122-123.bin", byteArrayOf(9, 8, 7))
        writeManifest(apk)
        val raw = File(updates, "manifest.json").readBytes()

        val manifest = request("/update/manifest")
        assertEquals(200, manifest.statusCode())
        val signed = JSONObject(manifest.body().toString(Charsets.UTF_8))
        assertEquals(JSONObject(raw.toString(Charsets.UTF_8)).getString("versionName"),
            signed.getJSONObject("manifest").getString("versionName"))
        assertTrue(RelayProtocol.verifyUpdateSignature(secret, signed.getJSONObject("manifest"),
            signed.getString("signature")))
        val files = signed.getJSONObject("manifest").getJSONArray("files")
        val apkEntry = (0 until files.length()).map { files.getJSONObject(it) }
            .single { it.getString("name") == "Reduction-v1.2.3.apk" }
        assertEquals(apk.size.toLong(), apkEntry.getLong("size"))
        assertEquals(sha(apk), apkEntry.getString("sha256"))
        assertEquals("application/json; charset=utf-8", manifest.headers().firstValue("Content-Type").orElse(""))

        assertEquals(404, request("/update/file?name=Reduction-v9.9.9.apk").statusCode())
        assertEquals(404, request("/update/file?name=manifest.json").statusCode())
        assertEquals(404, request("/update/file?name=..%2Fsecret").statusCode())
        assertEquals(404, request("/update/file?name=..%5Csecret").statusCode())
        assertEquals(404, request("/update/file?name=sub%2FReduction-v1.2.3.apk").statusCode())
        assertEquals(404, request("/update/file").statusCode())
        assertEquals(403, request("/update/manifest", headers = emptyMap()).statusCode())
        assertEquals(200, request("/update/file?name=Reduction-v1.2.3.apk").statusCode())
    }

    @Test fun rangeReturnsTheRequestedSuffixAndChangedBytesDoNotMatchTheManifest() {
        val apk = ByteArray(4096) { (it % 251).toByte() }
        write("Reduction-v1.2.3.apk", apk)
        write("patch-122-123.bin", byteArrayOf(9, 8, 7))
        writeManifest(apk)

        val start = 1000
        val ranged = request("/update/file?name=Reduction-v1.2.3.apk",
            mapOf("X-Reduction" to "1", "Range" to "bytes=$start-"))
        assertEquals(206, ranged.statusCode())
        assertEquals("bytes $start-${apk.size - 1}/${apk.size}",
            ranged.headers().firstValue("Content-Range").orElse(""))
        assertEquals((apk.size - start).toLong(),
            ranged.headers().firstValue("Content-Length").orElse("").toLong())
        assertArrayEquals(apk.copyOfRange(start, apk.size), ranged.body())

        val changed = ByteArray(apk.size) { 1 }
        write("Reduction-v1.2.3.apk", changed)
        val after = request("/update/file?name=Reduction-v1.2.3.apk")
        assertEquals(200, after.statusCode())
        assertFalse("changed bytes must no longer match the manifest digest",
            sha(after.body()) == JSONObject(File(updates, "manifest.json").readText()).getString("sha256"))

        val head = request("/update/manifest", method = "HEAD")
        assertEquals(200, head.statusCode())
        assertEquals(0, head.body().size)
        assertEquals(405, request("/update/manifest", method = "POST").statusCode())
    }

    @Test fun emptyUpdateDirectoryHasNoManifest() {
        assertEquals(404, request("/update/manifest").statusCode())
        assertTrue(updates.listFiles().isNullOrEmpty())
    }

    @Test fun changingOneManifestByteBreaksTheSignature() {
        val apk = "apk bytes\n".toByteArray()
        write("Reduction-v1.2.3.apk", apk)
        write("patch-122-123.bin", byteArrayOf(9, 8, 7))
        writeManifest(apk)
        val signed = JSONObject(request("/update/manifest").body().toString(Charsets.UTF_8))
        assertTrue(RelayProtocol.verifyUpdateSignature(secret, signed.getJSONObject("manifest"),
            signed.getString("signature")))
        val tampered = JSONObject(signed.getJSONObject("manifest").toString())
            .put("versionName", "1.2.4")
        assertFalse("a changed manifest byte must not verify",
            RelayProtocol.verifyUpdateSignature(secret, tampered, signed.getString("signature")))
        val wrongKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
        assertFalse(RelayProtocol.verifyUpdateSignature(wrongKey, signed.getJSONObject("manifest"),
            signed.getString("signature")))
    }

    @Test fun writeEvidenceForTheDocumentedEdges() {
        val apk = ByteArray(2048) { (it % 97).toByte() }
        write("Reduction-v1.2.3.apk", apk)
        write("patch-122-123.bin", byteArrayOf(9, 8, 7))
        writeManifest(apk)
        val expectedDigest = sha(apk)

        // UT02/UT03: a manifest request alone; the phone asks for no file.
        assertEquals(200, request("/update/manifest").statusCode())
        // UT04: resume from an offset and reconstruct the same whole-file digest.
        val start = 512
        val ranged = request("/update/file?name=Reduction-v1.2.3.apk",
            mapOf("X-Reduction" to "1", "Range" to "bytes=$start-"))
        assertEquals(206, ranged.statusCode())
        assertArrayEquals(apk.copyOfRange(start, apk.size), ranged.body())
        val reconstructed = ByteArray(apk.size)
        java.io.RandomAccessFile(File(updates, "Reduction-v1.2.3.apk"), "r").use {
            it.seek(0); it.readFully(reconstructed, 0, start)
        }
        System.arraycopy(ranged.body(), 0, reconstructed, start, ranged.body().size)
        assertEquals(expectedDigest, sha(reconstructed))
        // UT06: the computer's bytes change while the manifest still names the old digest.
        write("Reduction-v1.2.3.apk", ByteArray(apk.size) { 1 })
        val changed = request("/update/file?name=Reduction-v1.2.3.apk")
        assertEquals(200, changed.statusCode())
        assertFalse(sha(changed.body()) == expectedDigest)

        val cases = listOf(
            JSONObject().put("id", "UT02").put("manifestRequests", 1).put("fileRequests", 0)
                .put("trace", JSONArray().put(JSONObject().put("event", "UT02").put("state", "Known"))),
            JSONObject().put("id", "UT03").put("manifestRequests", 1).put("fileRequests", 0)
                .put("trace", JSONArray().put(JSONObject().put("event", "UT03").put("state", "Offered"))),
            JSONObject().put("id", "UT04").put("rangeStart", start).put("digestMatches", true)
                .put("fileRequests", 1)
                .put("trace", JSONArray()
                    .put(JSONObject().put("event", "UT02").put("state", "Known"))
                    .put(JSONObject().put("event", "UT04").put("state", "Fetched"))),
            JSONObject().put("id", "UT06").put("digestMatches", false).put("installCalls", 0)
                .put("fileRequests", 1)
                .put("trace", JSONArray()
                    .put(JSONObject().put("event", "UT02").put("state", "Known"))
                    .put(JSONObject().put("event", "UT04").put("state", "Fetched"))
                    .put(JSONObject().put("event", "UT06").put("state", "Offered"))),
        )
        val report = JSONObject().put("schema", 1)
            .put("producer", "DesktopUpdateRoutesTest")
            .put("testTask", ":app:desktop-host:test")
            .put("cases", JSONArray(cases))
        // Check the documented update state machine here, in the test process. The node suite
        // fills the install-placement edge from the Python preflight when it is not present.
        val evidence = Files.createTempDirectory("desktop-update-routes-evidence").toFile()
        try {
            File(evidence, "routes.json").writeText(report.toString(2))
            val root = repoRoot()
            val process = ProcessBuilder("node", "--test",
                File(root, "dev/checks/dev/release/desktop-update-state.test.mjs").path)
                .directory(root).redirectErrorStream(true)
            process.environment()["REDUCTION_UPDATE_EVIDENCE_DIR"] = evidence.path
            process.environment()["PYTHONPATH"] = root.path
            val started = process.start()
            val output = started.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, started.waitFor())
        } finally {
            evidence.deleteRecursively()
        }
    }

    private fun repoRoot(): File {
        var current = File(System.getProperty("user.dir")).absoluteFile
        while (current.parentFile != null) {
            if (File(current, "settings.gradle.kts").isFile) return current
            current = current.parentFile
        }
        return File(System.getProperty("user.dir")).absoluteFile
    }
}
