package com.mindtravel.reduction.app.desktophost.integrations

import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.plugin.tool.zhihu.ZhihuCliTool
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Stdio endpoint retained for already registered historical Windows Staff sessions. */
object ZhihuStaffMcp {
    @JvmStatic fun main(args: Array<String>) {
        val config = if (args.isEmpty()) DesktopRuntime.platform.paths.configDir else File(args.single())
        require(config.isAbsolute) { "配置目录须为绝对路径" }
        WorkflowPolicy.useConfig(config)
        val plugins = ToolPlugins(config)
        val tool = plugins.guard(ZhihuCliTool())
        fun enabled() = plugins.permits(tool.spec.name) && WorkflowPolicy.allows(WorkflowRole.WINDOWS_CODEX,tool.spec.name)
        val function = tool.spec.toJson().getJSONObject("function")
        val entry = JSONObject().put("name", tool.spec.name).put("description", tool.spec.description)
            .put("inputSchema", function.getJSONObject("parameters"))
        val writer = System.out.bufferedWriter(Charsets.UTF_8)
        System.`in`.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            val request = runCatching { JSONObject(line) }.getOrNull()
            if (request != null && !request.has("id")) return@forEachLine
            val response = JSONObject().put("jsonrpc", "2.0").put("id", request?.opt("id") ?: JSONObject.NULL)
            fun error(code: Int, message: String) { response.put("error", JSONObject().put("code", code).put("message", message)) }
            try {
                val params = request?.optJSONObject("params") ?: JSONObject()
                when (request?.optString("method")) {
                    null -> error(-32700, "Parse error")
                    "initialize" -> {
                        val requested = params.optString("protocolVersion")
                        val version = requested.takeIf { it in setOf("2024-11-05","2025-03-26","2025-06-18","2025-11-25") } ?: "2025-11-25"
                        response.put("result", JSONObject().put("protocolVersion", version)
                            .put("capabilities", JSONObject().put("tools", JSONObject()))
                            .put("serverInfo", JSONObject().put("name","reduction-zhihu").put("version","1.0")))
                    }
                    "ping" -> response.put("result", JSONObject())
                    "tools/list" -> response.put("result", JSONObject().put("tools",JSONArray().apply { if(enabled())put(entry) }))
                    "tools/call" -> {
                        require(enabled()) { "本工作区的原生 Staff 已关闭知乎工具" }
                        require(params.optString("name") == tool.spec.name) { "Unknown worker tool" }
                        val result = runCatching { tool.execute(params.getJSONObject("arguments").toString()) }
                        response.put("result", JSONObject().put("isError",result.isFailure)
                            .put("content",JSONArray().put(JSONObject().put("type","text")
                                .put("text",result.getOrElse { it.message ?: "知乎 CLI 调用失败" }))))
                    }
                    else -> error(-32601, "Method not found")
                }
            } catch (e: Exception) { error(-32602, e.message ?: "Invalid params") }
            writer.write(response.toString())
            writer.newLine()
            writer.flush()
        }
    }
}
