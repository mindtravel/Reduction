package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.model.chat.DiagnosticModelData
import com.mindtravel.reduction.model.chat.DiagnosticWireCapture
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

internal class DotResponsesHttp {
    private val client = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1))
        .readTimeout(0, TimeUnit.SECONDS).build()

    fun post(endpoint: String, body: ByteArray, cancellation: CancelSignal, timeout: Duration = Duration.ofSeconds(180),
             onDelta: ((String) -> Unit)? = null, diagnostic: DiagnosticContext? = null): String {
        val request = Request.Builder().url(endpoint).post(body.toRequestBody("application/json".toMediaType())).build()
        val call = client.newCall(request)
        call.timeout().timeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
        cancellation.ensureActive()
        val started = System.nanoTime()
        var completed = false
        var lines: DotResponseLines? = null
        try {
            cancellation.onCancel(call::cancel).use {
                call.execute().use { response ->
                    diagnostic?.event("model.http.response", JSONObject().put("boundary", "dot.http").put("httpStatus", response.code)
                        .put("elapsedNs", System.nanoTime() - started).putOpt("requestId", response.header("x-request-id")))
                    val received = DotResponseLines(if (response.isSuccessful) onDelta else null, diagnostic).also { lines = it }
                    response.body?.charStream()?.buffered()?.useLines { rows -> rows.forEach(received::accept) }
                    completed = true
                    return received.result() + "\nDOT_HTTP=" + response.code + "\n"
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
        } catch (error: Exception) {
            diagnostic?.failure("model.http.failure", error, JSONObject().put("boundary", "dot.http"),
                outcome = if (cancellation.isCancelled) "cancelled" else "failed")
            throw error
        } finally {
            lines?.close(completed)
            diagnostic?.event("model.http.closed", JSONObject().put("boundary", "dot.http").put("bodyReadComplete", completed)
                .put("elapsedNs", System.nanoTime() - started), if (completed) "ok" else "incomplete")
        }
    }
}

/** The parser on the caller still validates the terminal event and HTTP status before completing the turn. */
internal class DotResponseLines(private val onDelta: ((String) -> Unit)?, private val diagnostic: DiagnosticContext? = null) {
    private val body = StringBuilder()
    private val capture = DiagnosticWireCapture(diagnostic, "dot.transport.receive")
    fun accept(line: String) {
        capture.accept(line)
        if (onDelta != null && line.startsWith("data:")) {
            val event = runCatching { JSONObject(line.substringAfter(':').trim()) }.getOrNull()
            when (event?.optString("type")) {
                "response.output_text.delta" -> { onDelta.invoke(event.getString("delta")); return }
                "response.completed", "response.failed", "response.incomplete", "error" -> Unit
                else -> return
            }
        }
        if (onDelta != null && (line.isBlank() || line.startsWith("event:") || line.startsWith(":"))) return
        if (body.length + line.length > 8 * 1024 * 1024) throw NetworkException("Dot 服务响应过大")
        body.appendLine(line)
    }
    fun result() = body.toString()
    fun close(bodyReadComplete: Boolean) = capture.close(bodyReadComplete)
}
