package com.mindtravel.reduction.app.desktophost.transport

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One private stdio connection. No requests are sent to the user's running app-server. */
internal class CodexSampleRpc(private val process: Process) : AutoCloseable {
    private val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val inbox = LinkedBlockingQueue<JSONObject>()
    private val end = JSONObject()
    private var next = 0
    private val completedTurns = mutableSetOf<String>()
    init {
        Thread({
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.filter(String::isNotBlank).forEach { inbox.put(JSONObject(it)) }
                }
            } catch (_: Exception) {
                // The waiting RPC reports a closed protocol connection without logging its payload.
            } finally { inbox.offer(end) }
        },"codex-sample-rpc").apply { isDaemon=true;start() }
    }

    private fun write(packet: JSONObject) {
        writer.write(packet.toString())
        writer.newLine()
        writer.flush()
    }
    fun notify(method: String) = write(JSONObject().put("method",method))
    private fun begin(method: String, params: JSONObject): Int {
        val id = ++next
        write(JSONObject().put("id",id).put("method",method).put("params",params))
        return id
    }
    private fun receive(deadline: Long): JSONObject? {
        if (System.nanoTime() >= deadline) throw NetworkException("Codex 本机请求超时")
        val value = inbox.poll(100,TimeUnit.MILLISECONDS) ?: return null
        if (value === end) {
            inbox.offer(end)
            throw NetworkException("Codex 本机进程已退出")
        }
        if (!value.has("method")) return value
        if (value.has("id")) {
            write(JSONObject().put("id",value.get("id")).put("error",JSONObject().put("code",-32601).put("message","Unsupported method")))
        } else if (value.optString("method") == "turn/completed") {
            value.getJSONObject("params").getJSONObject("turn").let { completedTurns += it.getString("id") }
        }
        return null
    }
    fun call(method: String, params: JSONObject, timeout: Long = 20, sampleCancellation: CancelSignal? = null): JSONObject {
        val id = begin(method,params)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
        try {
            while(true) {
                sampleCancellation?.ensureActive()
                val result = receive(deadline) ?: continue
                if (result.optInt("id",-1) != id) continue
                if (result.has("error")) {
                    val message = result.getJSONObject("error").optString("message").take(260)
                    throw ApiException("Codex $method 失败：$message")
                }
                return result.getJSONObject("result")
            }
        } catch (failure: Exception) {
            if (method=="thread/sample") runCatching { begin("thread/sample/cancel",JSONObject().put("requestId",id)) }
            throw failure
        }
    }
    fun waitForTurn(id:String, cancel:CancelSignal) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!completedTurns.remove(id)) {
            cancel.ensureActive()
            receive(deadline)
        }
    }
    override fun close() {
        runCatching { writer.close() }
        try {
            if (!process.waitFor(2,TimeUnit.SECONDS)) {
                process.destroy()
                if (!process.waitFor(2,TimeUnit.SECONDS)) process.destroyForcibly()
            }
        } catch (_: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
        }
    }
}
