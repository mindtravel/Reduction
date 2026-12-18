package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** The small relay service in front of the desktop tunnel. Only a derived phone credential is sent. */
class PhoneRelayClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(65, TimeUnit.SECONDS).writeTimeout(65, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Raw(val status: Int, val body: ByteArray, val headers: Map<String, String>)
    data class Grant(val library: String, val reply: JSONObject)

    private val libraryPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

    fun pairInfo(cancellation: CancelSignal? = null): String {
        val reply = request("GET", backend("/api/pair/info"), null, null, null, cancellation, 8192)
        check(reply.status == 200) {
            when (reply.status) {
                426 -> "版本过旧，请同时升级电脑、服务器和手机上的 Reduction"
                503 -> "电脑暂时不可用"
                else -> "暂时无法读取电脑配对信息"
            }
        }
        val value = JSONObject(String(reply.body, Charsets.UTF_8)).getString("library")
        require(libraryPattern.matches(value)) { "配对信息中的个人库标识无效" }
        return value
    }

    fun redeem(packet: JSONObject, cancellation: CancelSignal? = null): Grant {
        val body = JSONObject().put("packet", packet).toString().toByteArray(Charsets.UTF_8)
        val reply = request("POST", backend("/api/pair/redeem"), null, body, null, cancellation, 8192)
        check(reply.status == 200) {
            when (reply.status) {
                426 -> "版本过旧，请同时升级电脑、服务器和手机上的 Reduction"
                400, 409 -> "连接码无效、已使用或已过期"
                503 -> "电脑暂时不可用"
                else -> "暂时无法兑换电脑连接码"
            }
        }
        val json = JSONObject(String(reply.body, Charsets.UTF_8))
        val library = json.getString("library")
        require(libraryPattern.matches(library)) { "配对回执中的个人库标识无效" }
        return Grant(library, json.getJSONObject("reply"))
    }

    fun sync(route: String, credential: String?, packet: JSONObject?, cancellation: CancelSignal? = null): JSONObject {
        val path = when (route) {
            "health" -> "/api/personal/health"
            "join" -> "/api/personal/join"
            "exchange" -> "/api/personal/exchange"
            "parts" -> "/api/personal/parts"
            "control" -> "/api/control/exchange"
            else -> error("不支持的转接协议")
        }
        val body = packet?.toString()?.toByteArray(Charsets.UTF_8)
        val limit = when (route) {
            "health", "join" -> 4096
            "exchange" -> 64 * 1024 * 1024
            "parts" -> 2 * 1024 * 1024
            else -> 17 * 1024 * 1024
        }
        val reply = request(if (route == "health") "GET" else "POST", backend(path), credential, body, null, cancellation, limit)
        // A gateway error means the desktop tunnel is reconnecting: the same request may be sent again.
        if (reply.status in RETRYABLE_STATUS) throw NetworkException("电脑暂时不可用")
        check(reply.status == 200) {
            when (reply.status) {
                426 -> "版本过旧，请同时升级电脑、服务器和手机上的 Reduction"
                401 -> "电脑配对已失效，请重新扫码连接"
                403 -> "电脑配对已失效，请重新扫码连接"
                409 -> "电脑个人库已变化，请重新扫码"
                else -> "暂时无法连接已配对的电脑"
            }
        }
        return try { JSONObject(String(reply.body, Charsets.UTF_8)) } catch (_: Exception) { error("电脑返回的同步回执无效") }
    }

    fun updateManifest(credential: String, cancellation: CancelSignal? = null): Raw =
        request("GET", backend("/api/update/manifest"), credential, null, null, cancellation, 65537)

    fun updateFileChunk(credential: String, name: String, start: Long, end: Long, cancellation: CancelSignal? = null): Raw {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) { "更新文件名无效" }
        require(start >= 0 && end >= start) { "更新文件范围无效" }
        return request("GET", backend("/api/update/file") + "?name=" + java.net.URLEncoder.encode(name, "UTF-8"),
            credential, null, "bytes=$start-$end", cancellation, 4 * 1024 * 1024)
    }

    private fun backend(path: String) = baseUrl.trimEnd('/') + path

    private fun request(method: String, url: String, credential: String?, body: ByteArray?, range: String?,
                        cancellation: CancelSignal?, limit: Int): Raw {
        cancellation?.ensureActive()
        val builder = Request.Builder().url(url)
            .header("X-Reduction-Relay", "1")
            .header("Accept", "application/json, application/octet-stream")
        if (credential != null) builder.header("Authorization", "Bearer $credential")
        if (range != null) builder.header("Range", range)
        if (method == "POST") builder.post((body ?: ByteArray(0)).toRequestBody("application/json".toMediaType()))
        val call = client.newCall(builder.build())
        val cancellationHandle = cancellation?.onCancel(call::cancel)
        try {
            cancellation?.ensureActive()
            call.execute().use { response ->
                val input = response.body?.byteStream() ?: ByteArray(0).inputStream()
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8_192)
                while (true) {
                    cancellation?.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= limit) { "电脑返回的数据过大" }
                    output.write(buffer, 0, count)
                }
                cancellation?.ensureActive()
                val headers = response.headers.names().associateWith { response.header(it).orEmpty() }
                return Raw(response.code, output.toByteArray(), headers)
            }
        } catch (error: Exception) {
            cancellation?.ensureActive()
            throw error
        } finally {
            cancellationHandle?.close()
        }
    }

    companion object {
        /** Relay or tunnel gateway errors; pairing and version refusals (401/403/409/426) are not retried. */
        val RETRYABLE_STATUS = setOf(502, 503, 504)
        const val DEFAULT_BASE_URL = "https://ai.7-sunday.com/Reduction/relay"
    }
}
