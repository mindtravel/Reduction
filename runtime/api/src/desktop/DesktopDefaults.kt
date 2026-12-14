package com.mindtravel.reduction.runtime.api.desktop

import org.json.JSONObject
import java.net.InetAddress

/** Defaults shared by the desktop launchers; product choices live in one resource. */
object DesktopDefaults {
    private val values: JSONObject by lazy {
        checkNotNull(javaClass.getResourceAsStream("/desktop-defaults.json")) {
            "The desktop defaults resource is missing"
        }.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    }

    val port: Int get() = values.getInt("port")
    val bindAddress: InetAddress by lazy {
        InetAddress.getByName(values.getString("bindHost")).also {
            require(it.isLoopbackAddress) { "Desktop service must bind to a loopback address" }
        }
    }
    val taskHarness: String get() = values.getString("taskHarness")
    val githubHost: String get() = values.getString("githubHost")
    val pcHost: String get() = values.getString("pcHost")
    val wakeWordEnabled: Boolean get() = values.getBoolean("wakeWordEnabled")
    val codexModel: String get() = requiredText("codexModel")
    val realtimeModel: String get() = requiredText("realtimeModel")
    val realtimeVoice: String get() = requiredText("realtimeVoice")

    fun linuxTool(name: String): String = values.getJSONObject("linuxTools").getString(name)

    fun windowsBrowserPaths(native: String?, x86: String?): List<String> {
        val configured = values.getJSONArray("windowsBrowsers")
        return (0 until configured.length()).mapNotNull { index ->
            val browser = configured.getJSONObject(index)
            val base = when (browser.getString("base")) {
                "native" -> native
                "x86" -> x86
                else -> error("Unknown Windows browser directory")
            }
            base?.takeIf(String::isNotBlank)?.let { java.io.File(it, browser.getString("path")).path }
        }.distinct()
    }

    fun localApi(id: String): String {
        val endpoints = values.getJSONObject("localApi")
        require(endpoints.has(id)) { "No default endpoint for $id" }
        return endpoints.getString(id)
    }

    private fun requiredText(key: String): String = values.getString(key).also {
        require(it.isNotBlank()) { "Desktop default $key must not be blank" }
    }
}
