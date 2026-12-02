package com.mindtravel.reduction.app.desktophost.transport

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Owns HTTP resources; model adapters decode the raw body fragments. */
internal class DotResponsesHttp(private val client: OkHttpClient = OkHttpClient.Builder()
    .protocols(listOf(Protocol.HTTP_1_1)).followRedirects(false).followSslRedirects(false).readTimeout(0, TimeUnit.SECONDS).build()) {

    fun post(endpoint: String, body: ByteArray, cancellation: CancelSignal, timeout: Duration = Duration.ofSeconds(180),
             onDelta: ((String) -> Unit)? = null, diagnostic: DiagnosticSpan? = null): ModelTransportResponse {
        val request = Request.Builder().url(endpoint).post(body.toRequestBody("application/json".toMediaType())).build()
        val call = client.newCall(request)
        call.timeout().timeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
        cancellation.ensureActive()
        val started = System.nanoTime()
        var completed = false
        try {
            cancellation.onCancel(call::cancel).use {
                call.execute().use { response ->
                    diagnostic?.event("model.http.response", JSONObject().put("boundary", "dot.http").put("httpStatus", response.code)
                        .put("elapsedNs", System.nanoTime() - started).putOpt("requestId", response.header("x-request-id")))
                    val received = StringBuilder()
                    response.body?.charStream()?.use { input ->
                        val buffer = CharArray(4096)
                        while (true) {
                            cancellation.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (received.length + count > 8 * 1024 * 1024) throw NetworkException("Dot 服务响应过大")
                            val fragment = String(buffer, 0, count)
                            received.append(fragment)
                            if (response.isSuccessful) onDelta?.invoke(fragment)
                        }
                    }
                    cancellation.ensureActive()
                    completed = true
                    return ModelTransportResponse(response.code, response.headers.toMultimap(), received.toString())
                }
            }
        } catch (error: IOException) {
            diagnostic?.failure("model.http.failure", error, JSONObject().put("boundary", "dot.http").put("cancelled", cancellation.isCancelled),
                outcome = if (cancellation.isCancelled) "cancelled" else "failed")
            cancellation.ensureActive()
            val message = when (error) {
                is ConnectException -> "无法连接 Dot 服务"
                is InterruptedIOException -> "Dot 服务请求超时"
                else -> "与 Dot 服务的连接中断"
            }
            throw NetworkException(message, error)
        } finally {
            diagnostic?.event("model.http.closed", JSONObject().put("boundary", "dot.http").put("bodyReadComplete", completed)
                .put("elapsedNs", System.nanoTime() - started), if (completed) "ok" else "incomplete")
        }
    }
}
