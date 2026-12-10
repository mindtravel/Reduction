package com.mindtravel.reduction.runtime.http

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.objectOrNull
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.stringOrNull
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DeepSeekHttp(
    client: OkHttpClient? = null,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val optionalKey: Boolean = false,
    private val log: (String) -> Unit = {},
    /** Provider-required request headers, e.g. a routing session for a subscription gateway. */
    private val headers: Map<String, String> = emptyMap()
) {

    private val httpClient by lazy { client ?: defaultClient() }

    companion object {
        /** One declaration for every local caller; the provider catalog remains the source. */
        val DEFAULT_BASE_URL: String
            get() = checkNotNull(ModelPlugins.provider("deepseek")?.defaultBaseUrl?.takeIf(String::isNotBlank)) {
                "模型插件目录缺少 deepseek 默认地址"
            }
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private const val MAX_REDIRECTS = 5
        private val RETRYABLE = setOf(502, 503, 504)

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            // Short: a connection that has not opened in this time is not going to, and the user is waiting.
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun withoutRedirects(): DeepSeekHttp = DeepSeekHttp(httpClient.newBuilder().followRedirects(false)
        .followSslRedirects(false).build(), baseUrl, optionalKey, log, headers)

    fun postJson(path: String, apiKey: String, body: JSONObject): JSONObject {
        val request = request(path, apiKey)
            .header("Content-Type", JSON_CONTENT_TYPE)
            .post(body.toString().toRequestBody(JSON_CONTENT_TYPE.toMediaType()))
            .build()
        return httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw httpError(response.code, text)
            }
            parseObject(text)
        }
    }

    fun postBytes(path: String, apiKey: String, body: JSONObject): ByteArray {
        val request = request(path, apiKey)
            .header("Content-Type", JSON_CONTENT_TYPE)
            .post(body.toString().toRequestBody(JSON_CONTENT_TYPE.toMediaType()))
            .build()
        return httpClient.newCall(request).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (!response.isSuccessful) {
                throw httpError(response.code, String(bytes, Charsets.UTF_8))
            }
            if (bytes.isEmpty()) throw ApiException("接口返回为空")
            bytes
        }
    }

    fun postMultipart(
        path: String,
        apiKey: String,
        fieldName: String,
        fileName: String,
        contentType: String,
        bytes: ByteArray
    ): JSONObject {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                fieldName,
                fileName,
                bytes.toRequestBody(contentType.toMediaType())
            )
            .build()
        val request = request(path, apiKey).post(body).build()
        return httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw httpError(response.code, text)
            }
            parseObject(text)
        }
    }

    fun stream(
        path: String,
        apiKey: String,
        body: JSONObject,
        cancellation: CancelSignal? = null,
        diagnostic: DiagnosticSpan? = null,
        onLine: (String) -> Unit
    ) {
        val request = request(path, apiKey)
            .header("Content-Type", JSON_CONTENT_TYPE)
            .post(body.toString().toRequestBody(JSON_CONTENT_TYPE.toMediaType()))
            .build()
        val call = httpClient.newCall(request)
        val started = java.time.Instant.now()
        val startedNs = System.nanoTime()
        diagnostic?.registerSecrets(apiKey)
        diagnostic?.event("model.wire.request", JSONObject().put("boundary", "http.send").put("method", "POST")
            .put("url", request.url.toString()).put("serializedBytes", body.toString().toByteArray(Charsets.UTF_8).size)
            .put("representation", "json_with_binary_evidence_and_hidden_reasoning_excluded")
            .put("body", DiagnosticModelData.visible(diagnostic, body)))
        var lineNumber = 0
        var completed = false
        val capture = DiagnosticWireCapture(diagnostic, "completions.http.receive")
        // The coroutine job cannot interrupt a blocking read; this is what does.
        val subscription=cancellation?.onCancel { call.cancel() }
        try {
            cancellation?.ensureActive()
            call.execute().use { response ->
                log("模型请求 $started · ${request.url.host} · HTTP ${response.code}")
                diagnostic?.event("model.http.response", JSONObject().put("httpStatus", response.code)
                    .put("elapsedNs", System.nanoTime() - startedNs).putOpt("requestId", response.header("x-request-id"))
                    .putOpt("contentType", response.header("content-type")))
                if (!response.isSuccessful) {
                    diagnostic?.let { context ->
                        val errorBody = response.body?.string().orEmpty()
                        context.event("model.http.error", JSONObject().put("httpStatus", response.code)
                            .put("body", DiagnosticModelData.packet(context, errorBody)), "failed")
                    }
                    throw httpError(response.code, "", request.url.host)
                }
                val source = response.body?.source() ?: throw ApiException("模型 API（${request.url.host}）返回了空响应")
                while (true) {
                    cancellation?.ensureActive()
                    val line = source.readUtf8Line() ?: break
                    lineNumber++
                    capture.accept(line)
                    onLine(line)
                    if (line.startsWith("data:") && line.substring(5).trim() == "[DONE]") { completed = true; break }
                }
            }
        } catch (t: CancellationException) {
            diagnostic?.failure("model.http.failure", t, JSONObject().put("cancelled", true))
            throw t
        } catch (t: ApiException) {
            diagnostic?.failure("model.http.failure", t)
            throw t
        } catch (t: Throwable) {
            diagnostic?.failure("model.http.failure", t, JSONObject().put("cancelled", cancellation?.isCancelled == true),
                outcome = if (cancellation?.isCancelled == true) "cancelled" else "failed")
            if (cancellation?.isCancelled == true) throw CancellationException("回复已取消")
            val reason = when (t) {
                is java.net.UnknownHostException -> "域名解析失败"
                is javax.net.ssl.SSLException -> "TLS 连接失败"
                is java.net.SocketTimeoutException -> "请求超时"
                is java.net.ConnectException -> "无法连接服务"
                is java.io.IOException -> "网络连接中断"
                else -> throw t
            }
            val message = "模型 API（${request.url.host}）$reason"
            log("模型请求 $started · $message")
            throw NetworkException(message, t)
        } finally {
            subscription?.close()
            capture.close(completed)
            diagnostic?.event("model.http.closed", JSONObject().put("doneObserved", completed).put("lineCount", lineNumber)
                .put("elapsedNs", System.nanoTime() - startedNs), if (completed) "ok" else "incomplete")
        }
    }

    private fun request(path: String, apiKey: String): Request.Builder {
        if (!optionalKey && apiKey.isBlank()) throw ApiException("API Key 为空")
        return Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .apply {
                if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
                for ((name, value) in headers) if (!name.equals("Authorization", ignoreCase = true))
                    header(name, value)
            }
    }

    private fun sameOrigin(current: HttpUrl, target: HttpUrl): Boolean =
        current.scheme == target.scheme && current.host == target.host && current.port == target.port

    private fun parseObject(text: String): JSONObject =
        try {
            JSONObject(text)
        } catch (t: Throwable) {
            throw ApiException("接口返回格式异常", t)
        }

    private fun httpError(code: Int, body: String, host: String? = null): ApiException {
        val detail = runCatching {
            JSONObject(body).objectOrNull("error")?.stringOrNull("message")
        }.getOrNull()?.takeIf { it.isNotBlank() }

        val base = when (code) {
            400 -> "请求参数有误"
            401 -> "API Key 无效或未授权"
            402 -> "账户余额不足"
            413 -> "上传内容过大"
            429 -> "请求过于频繁"
            503 -> "服务繁忙"
            504 -> "请求超时"
            else -> "请求失败（HTTP $code）"
        }
        val message = when {
            host != null -> "模型 API（$host，HTTP $code）$base"
            detail != null -> "$base：${detail.take(180)}"
            else -> base
        }
        // A gateway or server that is momentarily overwhelmed is the same to the user as no network.
        return if (code in RETRYABLE) NetworkException(message) else com.mindtravel.reduction.runtime.api.HttpStatusException(code, message)
    }
}
