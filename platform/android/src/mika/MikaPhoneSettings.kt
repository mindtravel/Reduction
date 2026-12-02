package com.mindtravel.reduction.platform.android.mika

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.platform.android.settings.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URI

/** This device's opt-in and credentials for Mika on Android loopback. */
internal class MikaPhoneSettings(private val repository: SettingsRepository, private val scope: CoroutineScope) {
    private class Connection(val port: Int, val token: String, val enabled: Boolean)

    private var generation = 0L
    private var checking = false
    private var message: String? = null
    private var checkError: String? = null

    private fun load(): Connection? = repository.loadMikaSettings()?.let(::JSONObject)?.let {
        Connection(MikaPhonePlugin.validatePort(it.getInt("port")), MikaPhonePlugin.validateToken(it.getString("token")), it.getBoolean("enabled"))
    }

    private fun replace(next: Connection?) {
        repository.saveMikaSettings(next?.let {
            JSONObject().put("port", it.port).put("token", it.token).put("enabled", it.enabled).toString()
        })
        generation++
        checking = false
        message = null
        checkError = null
    }

    private fun toPort(raw: String): Int {
        val url = runCatching { URI(raw.trim()) }.getOrNull()
        require(url != null && url.scheme.equals("http", true) && MikaPhonePlugin.isLocalHost(url.host) &&
            url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null &&
            url.rawPath in listOf("", "/", "/api/v1", "/api/v1/")) {
            "请输入本机 Mika 地址，例如 " + MikaPhonePlugin.endpoint(MikaPhonePlugin.DEFAULT_PORT)
        }
        return MikaPhonePlugin.validatePort(if (url.port == -1) MikaPhonePlugin.DEFAULT_PORT else url.port)
    }

    private fun state(connection: Connection?) = JSONObject()
        .put("enabled", connection?.enabled == true)
        .put("configured", connection != null)
        .put("baseUrl", MikaPhonePlugin.endpoint(connection?.port ?: MikaPhonePlugin.DEFAULT_PORT))
        .put("checking", checking)
        .apply {
            message?.let { put("message", it) }
            checkError?.let { put("error", it) }
        }

    @Synchronized
    fun manage(raw: String): String {
        try {
            require(raw.length <= 8192) { "Mika 设置请求过长" }
            val args = JSONObject(raw)
            if (args.optString("action") == "clear") {
                replace(null)
                return state(null).toString()
            }
            var connection = load()
            when (args.optString("action")) {
                "status" -> Unit
                "save" -> {
                    val port = toPort(args.optString("baseUrl"))
                    val token = (args.opt("token") as? String)?.takeIf { it.isNotBlank() }
                        ?: connection?.takeIf { it.port == port }?.token
                    requireNotNull(token) { "请输入 Mika 的网络访问令牌" }
                    connection = Connection(port, MikaPhonePlugin.validateToken(token), connection?.enabled == true)
                    replace(connection)
                }
                "toggle" -> {
                    val enabled = args.opt("enabled")
                    require(enabled is Boolean) { "插件开关状态无效" }
                    require(connection != null || !enabled) { "请先保存 Mika 连接" }
                    if ((connection?.enabled == true) != enabled) {
                        connection = connection?.let { Connection(it.port, it.token, enabled) }
                        replace(connection)
                    }
                }
                "check" -> {
                    requireNotNull(connection) { "请先保存 Mika 连接" }
                    if (!checking) check(connection)
                }
                else -> throw IllegalArgumentException("未知的 Mika 设置操作")
            }
            return state(connection).toString()
        } catch (error: Exception) {
            val detail = when (error) {
                is IllegalArgumentException, is ToolProblem -> error.message
                else -> "无法读取或保存 Mika 设置。可以清除连接后重新保存。"
            }
            return state(runCatching(::load).getOrNull()).put("error", detail ?: "Mika 设置无效").toString()
        }
    }

    private fun check(connection: Connection) {
        val current = generation
        checking = true
        message = null
        checkError = null
        scope.launch(Dispatchers.IO) {
            val result = runCatching { MikaPhonePlugin.check(connection.port, connection.token) }
            synchronized(this@MikaPhoneSettings) {
                if (generation == current) {
                    checking = false
                    val device = result.getOrNull()?.optJSONObject("device")
                    message = when {
                        result.isFailure -> null
                        device?.optBoolean("ready") == true && device.optBoolean("helper_available") -> "已连接 Mika，手机控制助手已就绪"
                        else -> "已连接 Mika。请在 Mika 中检查手机控制是否就绪"
                    }
                    checkError = result.exceptionOrNull()?.let {
                        if (it is ToolProblem) it.message else "无法连接本机 Mika"
                    }
                }
            }
        }
    }

    @Synchronized
    fun tools(): List<ChatTool> {
        val connection = runCatching(::load).getOrNull()?.takeIf { it.enabled } ?: return emptyList()
        val active = generation
        return MikaPhonePlugin.tools(connection.port, connection.token) {
            synchronized(this) {
                if (active != generation) throw ToolProblem("permission", "Mika 已停用或连接设置已变化，请重新发起请求")
            }
        }
    }
}
