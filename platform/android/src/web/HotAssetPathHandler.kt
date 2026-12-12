package com.mindtravel.reduction.platform.android.web

import android.content.Context
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import com.mindtravel.reduction.platform.android.update.AssetUpdater
import java.io.FileInputStream

class HotAssetPathHandler(
    context: Context,
    private val fallback: WebViewAssetLoader.PathHandler
) : WebViewAssetLoader.PathHandler {

    private val snapshot = AssetUpdater.pinAssets(context)

    override fun handle(path: String): WebResourceResponse? {
        val canonical = snapshot.file(path) ?: return fallback.handle(path)
        val mime = mimeFor(canonical.name)
        val encoding = if (mime.startsWith("text/") || mime.contains("javascript") ||
            mime.contains("json") || mime.contains("svg")
        ) "utf-8" else null
        return WebResourceResponse(mime, encoding, FileInputStream(canonical)).apply {
            setResponseHeaders(mapOf("Cache-Control" to "no-store"))
        }
    }

    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "js", "mjs" -> "application/javascript"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "pdf" -> "application/pdf"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }
}
