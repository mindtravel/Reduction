package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.model.chat.ModelTransportResponse
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** WSL needs Windows curl to reach the Windows loopback listener. This detail stays in the host. */
internal class DotResponsesShell(
    private val command: (Long) -> List<String> = { timeout -> listOf(
        "/mnt/c/Windows/System32/curl.exe", "--include", "--no-buffer", "--noproxy", "*", "--silent", "--show-error",
        "--max-time", timeout.toString(), "-H", "Content-Type: application/json", "--data-binary", "@-",
        "http://127.0.0.1:8788/v1/responses") },
    private val launch: (List<String>) -> Process = { ProcessBuilder(it).start() }
) {
    fun post(body: ByteArray, cancellation: CancelSignal, timeoutSeconds: Long,
             onDelta: ((String) -> Unit)? = null, diagnostic: DiagnosticContext? = null): ModelTransportResponse {
        cancellation.ensureActive()
        val process = try { launch(command(timeoutSeconds)) } catch (failure: java.io.IOException) {
            cancellation.ensureActive()
            throw NetworkException("无法启动 Dot 服务的命令传输", failure)
        }
        val stderr = Thread({ try {
            process.errorStream.use { input ->
                val bytes = ByteArray(1024)
                while (input.read(bytes) >= 0) { /* Drain without retaining private process output. */ }
            }
        } catch (_: java.io.IOException) { /* Cancellation closes the process streams. */ } }, "dot-curl-stderr").apply { isDaemon = true; start() }
        val subscription = cancellation.onCancel {
            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
        }
        var complete = false
        try {
            cancellation.ensureActive()
            process.outputStream.use { it.write(body) }
            val response = HostHttpResponse(onDelta)
            process.inputStream.bufferedReader().use { input ->
                val bytes = CharArray(4096)
                while (true) {
                    cancellation.ensureActive()
                    val count = input.read(bytes)
                    if (count < 0) break
                    response.accept(String(bytes, 0, count))
                }
            }
            cancellation.ensureActive()
            check(process.waitFor() == 0) { "Windows curl 请求失败" }
            val result = response.finish()
            complete = true
            return result
        } catch (failure: Exception) {
            cancellation.ensureActive()
            if (failure is NetworkException) throw failure
            throw NetworkException("与 Dot 服务的命令传输中断", failure)
        } finally {
            subscription.close()
            if (process.isAlive) process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            stderr.join(2_000)
            diagnostic?.event("model.shell.closed", JSONObject().put("boundary", "dot.windows_curl")
                .put("bodyReadComplete", complete).put("processExited", !process.isAlive), if (complete) "ok" else "incomplete")
        }
    }
}

/** Parses standard HTTP framing emitted by curl --include; never interprets provider JSON or SSE. */
internal class HostHttpResponse(private val onFragment: ((String) -> Unit)? = null) {
    private var status: Int? = null
    private val headers = linkedMapOf<String, MutableList<String>>()
    private val head = StringBuilder()
    private val body = StringBuilder()
    fun accept(fragment: String) {
        if (status != null) { append(fragment); return }
        head.append(fragment)
        while (status == null) {
            val end = Regex("\r?\n\r?\n").find(head) ?: run {
                require(head.length <= 65536) { "HTTP 响应头过长" }; return
            }
            val lines = head.substring(0, end.range.first).split(Regex("\r?\n"))
            val code = Regex("HTTP/[^ ]+ ([0-9]{3})(?: .*)?").matchEntire(lines.first())?.groupValues?.get(1)?.toInt()
                ?: throw NetworkException("命令未返回有效 HTTP 状态")
            val rest = head.substring(end.range.last + 1); head.clear(); head.append(rest)
            if (code < 200) continue
            status = code
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':'); require(colon > 0) { "HTTP 响应头无效" }
                headers.getOrPut(line.substring(0, colon)) { mutableListOf() }.add(line.substring(colon + 1).trim())
            }
            append(head.toString()); head.clear()
        }
    }
    private fun append(fragment: String) {
        if (body.length + fragment.length > 8 * 1024 * 1024) throw NetworkException("Dot 服务响应过大")
        body.append(fragment)
        if (status in 200..299) onFragment?.invoke(fragment)
    }
    fun finish(): ModelTransportResponse {
        val result = ModelTransportResponse(status ?: throw NetworkException("命令响应缺少完整 HTTP 头"), headers, body.toString())
        val lengths = result.headerValues("Content-Length").map { it.toLongOrNull() ?: throw NetworkException("HTTP 长度无效") }
        if (lengths.isNotEmpty() && (lengths.distinct().size != 1 || lengths.first() != result.body.toByteArray(Charsets.UTF_8).size.toLong()))
            throw NetworkException("HTTP 正文未完整读取")
        return result
    }
}
