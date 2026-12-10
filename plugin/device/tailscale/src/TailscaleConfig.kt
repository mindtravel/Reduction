package com.mindtravel.reduction.plugin.device.tailscale

import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class TailscaleConfig(
    val host: String,
    val port: Int,
    val user: String,
    val hostKey: String,
) {
    fun json() = JSONObject().put("host", host).put("port", port).put("user", user).put("hostKey", hostKey)

    companion object {
        private val hostKeyPattern = Regex("SHA256:[A-Za-z0-9+/]{43}=?")
        fun parse(value: JSONObject): TailscaleConfig {
            val host = value.optString("host").trim()
            val user = value.optString("user").trim()
            val hostKey = value.optString("hostKey").trim()
            val port = value.optInt("port", 0)
            require(host.isNotEmpty() && host.length <= 253 && host.none(Char::isISOControl)) { "SSH 主机无效" }
            require(user.isNotEmpty() && user.length <= 128 && user.none(Char::isISOControl)) { "SSH 用户无效" }
            require(port in 1..65535) { "SSH 端口无效" }
            require(hostKeyPattern.matches(hostKey)) { "SSH 主机指纹无效" }
            return TailscaleConfig(host, port, user, hostKey)
        }
    }
}

internal class TailscaleConfigStore(private val file: File) {
    fun read(): TailscaleConfig? {
        if (!file.isFile) return null
        return TailscaleConfig.parse(JSONObject(file.readText(StandardCharsets.UTF_8)))
    }

    fun write(value: TailscaleConfig) {
        val parent = file.parentFile
        parent.mkdirs()
        val temporary = File(parent, file.name + ".tmp")
        temporary.writeText(value.json().toString(), StandardCharsets.UTF_8)
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        fun defaultFile(
            environment: (String) -> String? = { name -> System.getenv(name) },
            home: () -> String = { System.getProperty("user.home") },
        ): File = File(
            environment("REDUCTION_TAILSCALE_CONFIG")?.takeIf(String::isNotBlank)
                ?: home() + "/.config/reduction/tailscale.json"
        )
    }
}
