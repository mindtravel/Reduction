package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.EncryptedAccountSession
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.sun.net.httpserver.HttpExchange
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

fun interface AccountHandler {
    fun respond(exchange: HttpExchange): Pair<Int, String>
}

internal class WindowsAccountHttp(
    directory: File,
    private val libraryId: () -> String,
    private val openBrowser: (URI) -> Unit,
) {
    private val client by lazy {
        val device = directory.toPath().resolve("account-device")
        val session = EncryptedAccountSession(device.resolve("session.v1")) { create ->
            DesktopSettingsKey.locked(device) { key ->
                if (create && Files.notExists(key, NOFOLLOW_LINKS)) writePrivateText(key, DesktopSettingsKey.generate())
                DesktopSettingsKey.read(key)
            }
        }
        AccountDeviceClient("desktop", session)
    }

    fun respond(exchange: HttpExchange): Pair<Int, String> {
        exchange.responseHeaders.set("Cache-Control", "no-store")
        if (exchange.requestMethod != "POST") return 405 to "{}"
        val h = exchange.requestHeaders
        val origin = "http://" + h.getFirst("Host")
        val referrer = runCatching { URI(h.getFirst("Referer")) }.getOrNull()
        if (h.getFirst("X-Reduction") != "1" || h.getFirst("Origin") != origin ||
            h.getFirst("Content-Type")?.substringBefore(';') != "application/json" ||
            h.getFirst("Sec-Fetch-Site") != "same-origin" || referrer == null || referrer.scheme != "http" ||
            "http://" + referrer.rawAuthority != origin || referrer.rawPath != "/") return 403 to "{}"
        val bytes = exchange.requestBody.use { it.readNBytes(513) }
        if (bytes.size > 512) return 413 to "{}"
        val request = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: return 400 to "{}"
        if (request.keySet() != setOf("action")) return 400 to "{}"
        val action = request.optString("action")
        if (action == "computer") {
            val ready = runCatching {
                val owner = client.sessionOwner() ?: return@runCatching false
                val health = client.relay("health", owner, null, null)
                health.optString("protocol") == PersonalWire.PROTOCOL && health.optString("library") == libraryId()
            }.getOrDefault(false)
            return 200 to JSONObject().put("ready", ready).toString()
        }
        val result = client.perform(action)
        val uri = result.browserUrl
        val state = if (uri != null && !runCatching {
            openBrowser(uri)
        }.isSuccess) client.browserUnavailable().presentation else result.presentation
        return 200 to state.toString()
    }
}
