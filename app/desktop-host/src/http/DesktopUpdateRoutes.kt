package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.pc.PhoneUpdateRoutes
import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLDecoder

/**
 * Read-only phone update files placed by the release install stage.
 *
 * The desktop signs the manifest with the paired phone key. Only files named by the current
 * manifest are served, and Range requests return bounded offsets so a relay can stream chunks.
 */
class DesktopUpdateRoutes(
    private val dataDirectory: File,
    private val port: Int,
    private val channel: String? = System.getenv("REDUCTION_CHANNEL"),
    private val pairing: () -> SealedPersonalExchange.Pairing? = { null },
) {
    private val updatesRoot = File(dataDirectory, "updates")

    data class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    fun handle(exchange: HttpExchange, listenerPort: Int = port): Boolean {
        val path = exchange.requestURI.rawPath
        if (path !in PhoneUpdateRoutes.paths) return false
        if (exchange.requestHeaders.getFirst("X-Reduction") != "1" ||
            !exchange.remoteAddress.address.isLoopbackAddress ||
            !LocalOrigin.allows(listenerPort, exchange.requestHeaders.getFirst("Host"),
                exchange.requestHeaders.getFirst("Origin"))
        ) {
            replyJson(exchange, 403, "{}")
            return true
        }
        val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to (it.value.firstOrNull() ?: "") }
        val reply = reply(exchange.requestMethod, path, exchange.requestURI.rawQuery, headers) ?: Reply(404, mapOf("Content-Type" to "application/json; charset=utf-8"), "{}".toByteArray())
        for ((key, value) in reply.headers) exchange.responseHeaders.set(key, value)
        val head = exchange.requestMethod == "HEAD"
        exchange.sendResponseHeaders(reply.status, if (head) -1 else reply.body.size.toLong())
        if (head) { exchange.close(); return true }
        exchange.responseBody.use { it.write(reply.body) }
        exchange.close()
        return true
    }

    fun reply(method: String, rawPath: String, rawQuery: String?, headers: Map<String, String>): Reply? {
        if (rawPath !in PhoneUpdateRoutes.paths) return null
        if (method != "GET" && method != "HEAD") return json(405, "{}")
        val directory = channelDirectory() ?: return json(404, "{}")
        return if (rawPath == PhoneUpdateRoutes.MANIFEST) serveManifest(directory, method)
        else serveFile(directory, rawPath, rawQuery, headers, method)
    }

    private fun channelDirectory(): File? {
        val explicit = channel?.trim()?.lowercase()?.takeIf { it == "beta" || it == "stable" }
        if (explicit != null) return File(updatesRoot, explicit)
        return updatesRoot.listFiles { file -> file.isDirectory && File(file, "manifest.json").isFile }
            ?.maxByOrNull(File::lastModified)
    }

    private fun serveManifest(directory: File, method: String): Reply {
        val manifestFile = File(directory, "manifest.json")
        if (!manifestFile.isFile) return json(404, "{}")
        val pair = pairing() ?: return json(404, "{}")
        val manifest = runCatching { JSONObject(manifestFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return json(404, "{}")
        val declared = declaredDigests(manifest)
        val files = JSONArray()
        for ((name, hash) in declared.entries.sortedBy { it.key }) {
            val file = File(directory, name)
            if (!file.isFile || file.canonicalFile.parentFile != directory.canonicalFile) return json(404, "{}")
            files.put(JSONObject().put("name", name).put("size", file.length()).put("sha256", hash))
        }
        val body = JSONObject(manifest.toString()).put("files", files)
        body.put("signature", pair.signManifest(body))
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val replyHeaders = mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Cache-Control" to "no-store",
            "ETag" to "\"${bytes.size}-${manifestFile.lastModified()}\""
        )
        return Reply(200, replyHeaders, if (method == "HEAD") ByteArray(0) else bytes)
    }

    private fun declaredDigests(manifest: JSONObject): Map<String, String> = buildMap {
        manifest.optString("apk").takeIf(String::isNotBlank)?.let { put(it, manifest.getString("sha256")) }
        manifest.optJSONObject("patch")?.let { patch ->
            patch.optString("apk").takeIf(String::isNotBlank)?.let { put(it, patch.getString("sha256")) }
        }
        manifest.optString("assetsZip").takeIf(String::isNotBlank)?.let { put(it, manifest.getString("assetsSha256")) }
        manifest.optJSONObject("windows")?.let { windows ->
            windows.optString("zip").takeIf(String::isNotBlank)?.let { put(it, windows.getString("sha256")) }
        }
    }

    private fun serveFile(directory: File, rawPath: String, rawQuery: String?, headers: Map<String, String>, method: String): Reply {
        val name = queryName(rawQuery) ?: return json(404, "{}")
        if (name.isBlank() || '/' in name || '\\' in name || ".." in name) return json(404, "{}")
        val manifest = runCatching { JSONObject(File(directory, "manifest.json").readText(Charsets.UTF_8)) }
            .getOrNull() ?: return json(404, "{}")
        if (name !in declaredDigests(manifest).keys) return json(404, "{}")
        val file = File(directory, name)
        if (!file.isFile || file.canonicalFile.parentFile != directory.canonicalFile) return json(404, "{}")
        val size = file.length()
        val range = headers["range"]?.trim()
        var start = 0L
        var end = size - 1
        val status = if (range != null && range.startsWith("bytes=")) {
            val parts = range.removePrefix("bytes=").split('-', limit = 2)
            start = parts.getOrNull(0)?.toLongOrNull() ?: -1L
            val endText = parts.getOrNull(1).orEmpty()
            val requestedEnd = if (endText.isEmpty()) size - 1 else endText.toLongOrNull() ?: -1L
            end = minOf(requestedEnd, size - 1)
            if (start < 0 || requestedEnd < start || start >= size) {
                return Reply(416, mapOf("Content-Type" to "application/json; charset=utf-8", "Content-Range" to "bytes */$size"), "{}".toByteArray())
            }
            206
        } else 200
        val length = if (status == 206) end - start + 1 else size
        val responseHeaders = buildMap {
            put("Content-Type", "application/octet-stream")
            put("Accept-Ranges", "bytes")
            put("ETag", "\"${size}-${file.lastModified()}\"")
            put("Content-Length", length.toString())
            if (status == 206) put("Content-Range", "bytes $start-$end/$size")
        }
        if (method == "HEAD") return Reply(status, responseHeaders, ByteArray(0))
        val bytes = ByteArray(length.toInt())
        RandomAccessFile(file, "r").use { input ->
            input.seek(start)
            input.readFully(bytes)
        }
        return Reply(status, responseHeaders, bytes)
    }

    private fun queryName(rawQuery: String?): String? {
        if (rawQuery == null) return null
        val values = rawQuery.split('&').map { part ->
            val key = part.substringBefore('=').let { URLDecoder.decode(it, Charsets.UTF_8) }
            key to URLDecoder.decode(part.substringAfter('=', ""), Charsets.UTF_8)
        }
        val name = values.filter { it.first == "name" }
        return if (name.size == 1) name.single().second else null
    }

    private fun json(status: Int, body: String) =
        Reply(status, mapOf("Content-Type" to "application/json; charset=utf-8"), body.toByteArray(Charsets.UTF_8))

    companion object {
        fun referencedFiles(manifest: JSONObject): Set<String> = buildSet {
            manifest.optString("apk").takeIf(String::isNotBlank)?.let(::add)
            manifest.optJSONObject("patch")?.optString("apk")?.takeIf(String::isNotBlank)?.let(::add)
            manifest.optString("assetsZip").takeIf(String::isNotBlank)?.let(::add)
            manifest.optJSONObject("windows")?.optString("zip")?.takeIf(String::isNotBlank)?.let(::add)
        }
    }
}
