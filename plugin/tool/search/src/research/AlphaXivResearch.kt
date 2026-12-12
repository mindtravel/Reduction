package com.mindtravel.reduction.plugin.tool.search.research

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults

import com.mindtravel.reduction.runtime.api.CancelSignal
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Streamable HTTP client restricted to the public literature discovery capability. */
object AlphaXivResearch {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(120, TimeUnit.SECONDS).build()

    fun query(raw: JSONObject): JSONObject {
        val question = raw.getString("question").trim()
        require(question.length in 1..3000) { "请填写研究问题，最多 3000 字" }
        val keywords = raw.getJSONArray("keywords").let { a ->
            (0 until a.length()).map { a.getString(it).trim() }.distinct()
        }
        require(keywords.size in 3..4 && keywords.all { it.length in 1..100 }) { "请输入 3 至 4 个不同的检索词" }
        val difficulty = raw.get("difficulty")
        require(difficulty is Int && difficulty in 1..10) { "检索深度需要 1 至 10 的整数" }
        return JSONObject().put("question", question).put("keywords", JSONArray(keywords)).put("difficulty", difficulty)
    }

    fun discover(input: JSONObject, token: String, cancellation: CancelSignal = CancelSignal()): String {
        require(token.isNotBlank()) { "请在桌面设置的研究插件中配置 alphaXiv，再继续本工单" }
        return exchange(query(input), token, DesktopDefaults.localApi("alphaXiv"), cancellation)
    }

    fun exchange(input: JSONObject, token: String, endpoint: String,
        cancellation: CancelSignal = CancelSignal()): String {
        var session: String? = null
        var version = "2025-03-26"
        fun send(method: String, params: JSONObject, id: Int? = null): JSONObject {
            cancellation.ensureActive()
            val rpc = JSONObject().put("jsonrpc","2.0").put("method",method).put("params",params)
            if (id != null) rpc.put("id",id)
            val request = Request.Builder().url(endpoint)
                .header("Authorization","Bearer $token").header("Accept","application/json, text/event-stream")
                .post(rpc.toString().toRequestBody("application/json".toMediaType()))
            if (method != "initialize") request.header("MCP-Protocol-Version",version)
            session?.let { request.header("Mcp-Session-Id",it) }
            val call = client.newCall(request.build())
            val subscription = cancellation.onCancel(call::cancel)
            try {
                return call.execute().use { response ->
                    if (!response.isSuccessful) throw com.mindtravel.reduction.runtime.api.HttpStatusException(response.code, "alphaXiv 返回 HTTP ${response.code}")
                    if (method == "initialize") session = response.header("Mcp-Session-Id")
                    if (id == null) return@use JSONObject()
                    val body = requireNotNull(response.body)
                    val packet = if (body.contentType()?.subtype == "event-stream") {
                        val source=body.source()
                        var size=0
                        val data=StringBuilder()
                        var matched: JSONObject? = null
                        while(matched==null && !source.exhausted()){
                            val line=source.readUtf8LineStrict(256L*1024-size)
                            size += line.toByteArray().size+1
                            require(size <= 256*1024) { "alphaXiv 返回的数据过长" }
                            if (line.startsWith("data:")) data.appendLine(line.substring(5).trimStart())
                            else if(line.isEmpty() && data.isNotEmpty()){
                                val event=JSONObject(data.toString())
                                if(event.opt("id")==id) matched=event
                                data.setLength(0)
                            }
                        }
                        requireNotNull(matched) { "alphaXiv 未返回请求结果" }
                    } else {
                        val bytes=body.byteStream().readNBytes(256*1024+1)
                        require(bytes.size<=256*1024) { "alphaXiv 返回的数据过长" }
                        JSONObject(bytes.decodeToString())
                    }
                    require(packet.optString("jsonrpc")=="2.0" && packet.opt("id")==id && !packet.has("error")) { "alphaXiv MCP 请求失败：$method" }
                    packet.getJSONObject("result")
                }
            } finally {
                subscription.close()
            }
        }

        try {
            val init = send("initialize", JSONObject().put("protocolVersion",version).put("capabilities",JSONObject())
                .put("clientInfo",JSONObject().put("name","reduction").put("version","1")),1)
            version = init.getString("protocolVersion")
            require(version in setOf("2025-03-26","2025-06-18","2025-11-25")) { "alphaXiv MCP 协议版本不受支持" }
            send("notifications/initialized",JSONObject())
            val result=send("tools/call",JSONObject().put("name","discover_papers").put("arguments",input),2)
            require(!result.optBoolean("isError")) { "alphaXiv 检索失败，请核对授权和请求" }
            val content=result.getJSONArray("content")
            val text=(0 until content.length()).map(content::getJSONObject).filter { it.optString("type")=="text" }
                .joinToString("\n") { it.getString("text") }.trim()
            require(text.length in 1..64000) { "alphaXiv 未返回可显示的论文列表或结果过长" }
            return text
        } finally {
            session?.let {
                val end=Request.Builder().url(endpoint).delete().header("Authorization","Bearer $token")
                    .header("MCP-Protocol-Version",version).header("Mcp-Session-Id",it).build()
                runCatching {
                    val call = client.newCall(end)
                    call.timeout().timeout(3, TimeUnit.SECONDS)
                    call.execute().close()
                }
            }
        }
    }
}
