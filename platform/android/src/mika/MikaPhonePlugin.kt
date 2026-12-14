package com.mindtravel.reduction.platform.android.mika

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts

import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.plugin.device.mika.MikaPhoneTools
import com.mindtravel.reduction.plugin.device.mika.MikaTransport
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Access Mika's task API on this Android device. The credentials never leave loopback. */
internal object MikaPhonePlugin {
    const val DEFAULT_PORT = BuildConfig.MIKA_PHONE_PORT
    private const val CHECK_TIMEOUT_SECONDS = 5
    private const val MAX_RESPONSE_BYTES = 512L * 1024
    // Mika v0.1.50 generates 32 random bytes as a 43-character URL-safe Base64 token.
    private val bearer = Regex("[A-Za-z0-9._~+/=-]{32,512}")
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(55, TimeUnit.SECONDS)
        .build()

    fun validatePort(port: Int): Int {
        require(port in 1024..65535) { "Mika 端口应为 1024 至 65535 的整数" }
        return port
    }

    fun endpoint(port: Int): String = "http://" + BuildConfig.PHONE_BACKEND_HOST + ":" + validatePort(port)

    fun isLocalHost(host: String?): Boolean =
        host.equals(LoopbackHosts.name, ignoreCase = true) ||
            host?.removeSurrounding("[", "]") == BuildConfig.PHONE_BACKEND_HOST.removeSurrounding("[", "]")

    fun validateToken(token: String): String = token.trim().also {
        require(bearer.matches(it)) { "请输入从 Mika 复制的访问令牌" }
    }

    fun check(port: Int, token: String): JSONObject = Connection(port, token).check()

    fun tools(port: Int, token: String, checkEnabled: () -> Unit): List<ChatTool> =
        MikaPhoneTools(Connection(port, token, checkEnabled)).tools()

    private class Connection(port: Int, token: String, private val checkEnabled: () -> Unit = {}) : MikaTransport {
        private val base = endpoint(port) + "/api/v1"
        private val secret = validateToken(token)

        override fun check(): JSONObject {
            val api = request("", timeoutSeconds = CHECK_TIMEOUT_SECONDS)
            val capabilities = api.optJSONArray("capabilities")
            if (api.optInt("api_version") != 1 || capabilities == null ||
                (0 until capabilities.length()).none { capabilities.optString(it) == "tasks" }) {
                throw ToolProblem("mika_protocol", "此端口未提供兼容的 Mika 任务接口")
            }
            val deviceState = request("/device", timeoutSeconds = CHECK_TIMEOUT_SECONDS)
            val device = deviceState.optJSONObject("device") ?: deviceState
            if (device.opt("ready") !is Boolean || device.opt("helper_available") !is Boolean) {
                throw ToolProblem("mika_protocol", "Mika 未返回有效的设备状态")
            }
            return JSONObject().put("connection", "ok").put("transport", "loopback").put("api_version", 1)
                .put("server_version", api.optString("server_version"))
                .put("device", device)
        }

        override fun run(requestId: String, goal: String): JSONObject =
            request("/tasks", JSONObject().put("goal", goal).put("request_id", requestId))

        override fun status(taskId: String, waitSeconds: Int?): JSONObject =
            if (waitSeconds == null) request("/tasks/$taskId")
            else request("/tasks/$taskId/wait", JSONObject().put("timeout_s", waitSeconds), waitSeconds + 5)

        override fun reply(taskId: String, action: String, text: String): JSONObject =
            request("/tasks/$taskId/$action", JSONObject().put("text", text))

        override fun cancel(taskId: String): JSONObject = request("/tasks/$taskId/cancel", JSONObject())

        private fun request(path: String, body: JSONObject? = null, timeoutSeconds: Int = 12): JSONObject {
            checkEnabled()
            val request = Request.Builder().url(base + path)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $secret")
                .apply { if (body != null) post(body.toString().toRequestBody(jsonMediaType)) }.build()
            val call = http.newCall(request).apply { timeout().timeout(timeoutSeconds.toLong(), TimeUnit.SECONDS) }
            val result = try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw responseProblem(response.code)
                    val source = response.body?.source() ?: throw ToolProblem("mika_protocol", "Mika 未返回结果")
                    if (source.request(MAX_RESPONSE_BYTES + 1)) throw ToolProblem("mika_protocol", "Mika 返回内容过大")
                    val parsed = runCatching { JSONObject(source.readUtf8()) }.getOrNull()
                        ?: throw ToolProblem("mika_protocol", "Mika 未返回有效 JSON")
                    redact(parsed)
                }
            } catch (_: InterruptedIOException) {
                throw ToolProblem("mika_timeout", "Mika 响应超时。若已提交任务，请先查状态再重试。")
            } catch (_: IOException) {
                throw ToolProblem("mika_unavailable", "无法连接本机 Mika。请确认 Mika 已开启网络访问并核对监听端口。")
            }
            checkEnabled()
            return result
        }

        private fun redact(obj: JSONObject): JSONObject = JSONObject().apply {
            for (key in obj.keys()) put(redactText(key), redactValue(obj.opt(key)))
        }

        private fun redactValue(value: Any?): Any? = when (value) {
            is JSONObject -> redact(value)
            is JSONArray -> JSONArray().apply {
                for (index in 0 until value.length()) put(redactValue(value.opt(index)))
            }
            is String -> redactText(value)
            else -> value
        }

        private fun redactText(text: String) = text.replace(secret, "[redacted]")

        private fun responseProblem(status: Int): ToolProblem = when (status) {
            400 -> ToolProblem("mika_invalid_request", "Mika 拒绝了请求参数")
            401, 403 -> ToolProblem("mika_auth", "Mika 未授权。请在 Mika 中重新复制访问令牌。")
            404 -> ToolProblem("mika_not_found", "Mika 未找到该任务或接口")
            409 -> ToolProblem("mika_conflict", "Mika 无法在当前任务状态下处理此请求。请先查询状态。")
            410 -> ToolProblem("mika_gone", "Mika 已清理该任务的记录")
            429 -> ToolProblem("mika_rate_limited", "Mika 请求受限，请稍后再查状态")
            else -> ToolProblem("mika_http_$status", "Mika 返回 HTTP $status")
        }
    }
}
