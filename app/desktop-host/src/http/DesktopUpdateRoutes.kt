package com.mindtravel.reduction.app.desktophost.http

import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLDecoder

/**
 * Read-only phone update files placed by the release install stage.
 *
 * The phone reaches these paths over its paired SSH connection to this machine's loopback
 * service. Only files named by the current manifest are served; anything else is a 404.
 */
internal class DesktopUpdateRoutes(
    private val dataDirectory: File,
    private val port: Int,
    private val channel: String? = System.getenv("REDUCTION_CHANNEL"),
    private val signer: (JSONObject) -> String? = { null },
) {
    private val updatesRoot = File(dataDirectory, "updates")

    fun handle(exchange: HttpExchange, listenerPort: Int = port, relayAuthorized: Boolean = false): Boolean {
        val path = exchange.requestURI.rawPath
        if (path != "/update/manifest" && path != "/update/file") return false
        if (exchange.requestMethod != "GET" && exchange.requestMethod != "HEAD") {
            replyJson(exchange, 405, "{}")
            return true
        }
        if (!relayAuthorized && (exchange.requestHeaders.getFirst("X-Reduction") != "1" ||
                !exchange.remoteAddress.address.isLoopbackAddress ||
                !LocalOrigin.allows(listenerPort, exchange.requestHeaders.getFirst("Host"),
                    exchange.requestHeaders.getFirst("Origin")))
        ) {
            replyJson(exchange, 403, "{}")
            return true
        }
        val directory = channelDirectory()
        if (directory == null) {
            miss(exchange)
            return true
        }
        if (path == "/update/manifest") serveManifest(exchange, directory) else serveFile(exchange, directory)
        return true
    }

    private fun channelDirectory(): File? {
        val explicit = channel?.trim()?.lowercase()?.takeIf { it == "beta" || it == "stable" }
        if (explicit != null) return File(updatesRoot, explicit)
        return updatesRoot.listFiles { file -> file.isDirectory && File(file, "manifest.json").isFile }
            ?.maxByOrNull(File::lastModified)
    }

    private fun serveManifest(exchange: HttpExchange, directory: File) {
        val manifest = File(directory, "manifest.json")
        if (!manifest.isFile) return miss(exchange)
        val parsed = runCatching { JSONObject(manifest.readText(Charsets.UTF_8)) }.getOrNull()
            ?: return miss(exchange)
        val served = withFileEntries(parsed, directory)
        val signature = signer(served) ?: return replyJson(exchange, 503, """{"error":"not_paired"}""")
        val body = JSONObject().put("manifest", served).put("signature", signature)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("ETag", "\"${bytes.size}-${manifest.lastModified()}\"")
        send(exchange, 200, bytes)
    }

    /** Every served manifest names each file with its size and digest, so the phone can verify it. */
    private fun withFileEntries(manifest: JSONObject, directory: File): JSONObject {
        val entries = JSONArray()
        for ((name, digest) in digestEntries(manifest)) {
            val file = File(directory, name)
            entries.put(JSONObject().put("name", name).put("size", file.length()).put("sha256", digest))
        }
        return JSONObject(manifest.toString()).put("files", entries)
    }

    private fun digestEntries(manifest: JSONObject): List<Pair<String, String>> = buildList {
        fun add(name: String?, digest: String?) {
            if (!name.isNullOrBlank() && !digest.isNullOrBlank()) add(name to digest)
        }
        add(manifest.optString("apk").takeIf(String::isNotBlank), manifest.optString("sha256").takeIf(String::isNotBlank))
        manifest.optJSONObject("patch")?.let {
            add(it.optString("apk").takeIf(String::isNotBlank), it.optString("sha256").takeIf(String::isNotBlank))
        }
        add(manifest.optString("assetsZip").takeIf(String::isNotBlank),
            manifest.optString("assetsSha256").takeIf(String::isNotBlank))
        manifest.optJSONObject("windows")?.let {
            add(it.optString("zip").takeIf(String::isNotBlank), it.optString("sha256").takeIf(String::isNotBlank))
        }
        manifest.optJSONArray("files")?.let { files ->
            for (index in 0 until files.length()) {
                val entry = files.optJSONObject(index) ?: continue
                add(entry.optString("name").takeIf(String::isNotBlank),
                    entry.optString("sha256").takeIf(String::isNotBlank))
            }
        }
    }

    private fun serveFile(exchange: HttpExchange, directory: File) {
        val name = queryName(exchange) ?: return miss(exchange)
        if (name.isBlank() || '/' in name || '\\' in name || ".." in name) return miss(exchange)
        val manifest = runCatching { JSONObject(File(directory, "manifest.json").readText(Charsets.UTF_8)) }
            .getOrNull() ?: return miss(exchange)
        if (name !in referencedFiles(manifest)) return miss(exchange)
        val file = File(directory, name)
        if (!file.isFile || file.canonicalFile.parentFile != directory.canonicalFile) return miss(exchange)
        val size = file.length()
        val range = exchange.requestHeaders.getFirst("Range")?.trim()
        var start = 0L
        val status = if (range != null && range.startsWith("bytes=") && range.endsWith("-")) {
            start = range.removePrefix("bytes=").removeSuffix("-").toLongOrNull() ?: -1L
            if (start < 0 || start >= size) {
                exchange.responseHeaders.set("Content-Range", "bytes */$size")
                replyJson(exchange, 416, "{}")
                return
            }
            206
        } else 200
        val length = size - start
        val headers = buildMap {
            put("Content-Type", "application/octet-stream")
            put("Accept-Ranges", "bytes")
            put("ETag", "\"${size}-${file.lastModified()}\"")
            put("Content-Length", length.toString())
            if (status == 206) put("Content-Range", "bytes $start-${size - 1}/$size")
        }
        for ((key, value) in headers) exchange.responseHeaders.set(key, value)
        val head = exchange.requestMethod == "HEAD"
        exchange.sendResponseHeaders(status, if (head) -1 else length)
        if (head) return
        exchange.responseBody.use { output ->
            RandomAccessFile(file, "r").use { input ->
                input.seek(start)
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
        }
    }

    private fun send(exchange: HttpExchange, status: Int, bytes: ByteArray) {
        exchange.sendResponseHeaders(status, if (exchange.requestMethod == "HEAD") -1 else bytes.size.toLong())
        if (exchange.requestMethod == "HEAD") return
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun queryName(exchange: HttpExchange): String? {
        val query = exchange.requestURI.rawQuery ?: return null
        val values = query.split('&').map { part ->
            val key = part.substringBefore('=').let { URLDecoder.decode(it, Charsets.UTF_8) }
            key to URLDecoder.decode(part.substringAfter('=', ""), Charsets.UTF_8)
        }
        val name = values.filter { it.first == "name" }
        return if (name.size == 1) name.single().second else null
    }

    private fun miss(exchange: HttpExchange) = replyJson(exchange, 404, "{}")

    companion object {
        fun referencedFiles(manifest: JSONObject): Set<String> = buildSet {
            manifest.optString("apk").takeIf(String::isNotBlank)?.let(::add)
            manifest.optJSONObject("patch")?.optString("apk")?.takeIf(String::isNotBlank)?.let(::add)
            manifest.optString("assetsZip").takeIf(String::isNotBlank)?.let(::add)
            manifest.optJSONObject("windows")?.optString("zip")?.takeIf(String::isNotBlank)?.let(::add)
            manifest.optJSONArray("files")?.let { files ->
                for (index in 0 until files.length()) {
                    files.optJSONObject(index)?.optString("name")?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
    }
}
