package com.mindtravel.reduction.desktop

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Identifies the package of the JAR that loaded this class, independently of launcher arguments. */
internal object WindowsPackage {
    val identity: JSONObject? by lazy {
        if (!System.getProperty("os.name").startsWith("Windows")) return@lazy null
        val jar = File(WindowsPackage::class.java.protectionDomain.codeSource.location.toURI())
        if (!jar.isFile) return@lazy null
        val manifest = File(jar.parentFile.parentFile, "release-manifest.json")
        if (!manifest.isFile) return@lazy null
        val bytes = manifest.readBytes()
        val release = JSONObject(bytes.toString(Charsets.UTF_8))
        val source = ZipFile(jar).use {
            it.getInputStream(requireNotNull(it.getEntry("reduction-source-version.txt"))).bufferedReader().use { reader ->
                reader.readText().trim()
            }
        }
        val jarHash = jar.inputStream().buffered().use { stream ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                val count = stream.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
            digest.digest().hex()
        }
        JSONObject().put("releaseId", release.getString("releaseId"))
            .put("sourceVersion", source).put("desktopJarSha256", jarHash)
            .put("manifestSha256", MessageDigest.getInstance("SHA-256").digest(bytes).hex())
    }

    fun checkStartup() {
        val loaded = identity
        val expected = System.getenv("REDUCTION_WINDOWS_PACKAGE_ID")
        check(expected.isNullOrBlank() || expected == loaded?.getString("releaseId")) {
            "The desktop JAR is outside the expected Windows package."
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
