package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles



import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.sun.net.httpserver.HttpExchange
import java.net.URL
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/** Only displayable media keeps its MIME type; everything else is an opaque download. */
internal fun cardMediaContentType(extension: String): String = when (extension.lowercase()) {
    "png" -> "image/png"
    "svg" -> "image/svg+xml"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "m4a", "aac" -> "audio/mp4"
    "mp3" -> "audio/mpeg"
    "wav" -> "audio/wav"
    "ogg" -> "audio/ogg"
    "flac" -> "audio/flac"
    "webm" -> "audio/webm"
    "mp4" -> "video/mp4"
    "mov" -> "video/quicktime"
    "pdf" -> "application/pdf"
    else -> "application/octet-stream"
}

/** Classpath assets and card originals, including their response headers and validators. */
internal class DesktopHttpResources(
    private val conversation: Conversation,
    private val cards: CardRepository,
    private val cardFiles: CardFiles,
    private val classLoader: ClassLoader,
    private val pluginCatalog: (String) -> String? = { null },
) {
    fun serveFile(exchange: HttpExchange, path: String) {
        if (path.startsWith("/message-original/")) {
            val parts = path.removePrefix("/message-original/").split('/')
            val original = if (parts.size == 2) conversation.original(parts[0], parts[1]) else null
            if (original == null) return replyJson(exchange, 404, "")
            exchange.responseHeaders.set("Content-Type", original.first)
            exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
            exchange.responseHeaders.set("Content-Security-Policy", "default-src 'none'; sandbox")
            original.second.use { input ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { output -> input.copyTo(output) }
            }
            return
        }
        if (path.startsWith("/card-media/file/")) {
            val (blob, meta) = cardFiles.attachedFile(path.substringAfterLast('/')) ?: return replyJson(exchange, 404, "")
            exchange.responseHeaders.add("Content-Security-Policy", "sandbox; default-src 'none'")
            exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
            exchange.responseHeaders.add("Content-Type", meta.getString("type"))
            exchange.responseHeaders.add("Content-Disposition", "attachment")
            exchange.sendResponseHeaders(200, blob.length())
            exchange.responseBody.use { out -> blob.inputStream().use { it.copyTo(out) } }
            return
        }
        if (path.startsWith("/card-media/")) {
            // Pictures and sound kept with the cards, by their id.
            val file = cards.heldFile(path.removePrefix("/card-media/")) ?: return replyJson(exchange, 404, "")
            exchange.responseHeaders.add("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
            exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
            exchange.responseHeaders.add("Content-Disposition", "attachment")
            exchange.responseHeaders.add("Content-Type", cardMediaContentType(file.extension))
            exchange.sendResponseHeaders(200, file.length())
            exchange.responseBody.use { out -> file.inputStream().use { it.copyTo(out) } }
            return
        }
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        if (".." in name) return replyJson(exchange, 404, "")
        if (name.startsWith("plugins/") && name.endsWith("-catalog.json")) {
            val kind = name.removePrefix("plugins/").removeSuffix("-catalog.json")
            val generated = pluginCatalog(kind) ?: return replyJson(exchange, 404, "")
            val bytes = generated.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            return
        }
        val resource = classLoader.getResource(name) ?: return replyJson(exchange, 404, "")
        if (name == "gaze-webgazer/frame.html") {
            exchange.responseHeaders.add("Content-Security-Policy", "sandbox allow-scripts")
        } else if (name.startsWith("gaze-webgazer/vendor/")) {
            // The opaque tracker frame can fetch bundled models, but cannot read the app's API.
            exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
        }
        val type = TYPES[name.substringAfterLast('.')]
        exchange.responseHeaders.add("Content-Type", type ?: "application/octet-stream")
        if (name != "index.html" && (type != null || name.startsWith("gaze-webgazer/vendor/"))) {
            return serveWebAsset(exchange, resource)
        }
        val bytes = resource.readBytes()
        val content = if (name == "index.html") {
            // The phone's page, with the computer's stand-in for the app loaded ahead of it.
            String(bytes, Charsets.UTF_8).replace(
                "</head>", "<link rel=\"icon\" href=\"./icon.png\" />\n<link rel=\"stylesheet\" href=\"./desktop.css\" />\n<script src=\"./desktop.js\"></script>\n</head>"
            ).toByteArray(Charsets.UTF_8)
        } else {
            bytes
        }
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.sendResponseHeaders(200, content.size.toLong())
        exchange.responseBody.use { it.write(content) }
    }

    // Only JAR entries are immutable for this class loader. Development overlays may change in place.
    private val jarAssetTags = ConcurrentHashMap<String, String>()

    private fun serveWebAsset(exchange: HttpExchange, resource: URL) {
        exchange.responseHeaders.set("Cache-Control", "private, no-cache")
        val jarKey = resource.takeIf { it.protocol == "jar" }?.toExternalForm()
        val knownTag = jarKey?.let(jarAssetTags::get)
        if (knownTag != null && notModified(exchange, knownTag)) return

        val bytes = resource.readBytes()
        if (knownTag == null) {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val tag = "\"${HexFormat.of().formatHex(digest)}\""
            if (jarKey != null) jarAssetTags[jarKey] = tag
            if (notModified(exchange, tag)) return
        }
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun notModified(exchange: HttpExchange, tag: String): Boolean {
        exchange.responseHeaders.set("ETag", tag)
        val conditions = exchange.requestHeaders["If-None-Match"] ?: return false
        val matches = conditions.any { field ->
            field.trim() == "*" || field.split(',').any { it.trim().removePrefix("W/") == tag }
        }
        if (matches) {
            exchange.sendResponseHeaders(304, -1)
            exchange.close()
        }
        return matches
    }

    private companion object {
        val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
            "png" to "image/png", "svg" to "image/svg+xml", "woff2" to "font/woff2", "woff" to "font/woff", "ttf" to "font/ttf",
            "json" to "application/json", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp", "gif" to "image/gif",
            "m4a" to "audio/mp4", "aac" to "audio/mp4", "mp3" to "audio/mpeg", "wav" to "audio/wav", "ogg" to "audio/ogg",
            "webm" to "audio/webm", "flac" to "audio/flac", "pdf" to "application/pdf", "mp4" to "video/mp4", "mov" to "video/quicktime",
            "wasm" to "application/wasm", "mjs" to "text/javascript; charset=utf-8", "bcmap" to "application/octet-stream", "pfb" to "application/octet-stream"
        )
    }
}
