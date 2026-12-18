package com.mindtravel.reduction.plugin.device.tailscale

import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import org.json.JSONObject

internal class TailscaleTools(
    private val configStore: TailscaleConfigStore = TailscaleConfigStore(TailscaleConfigStore.defaultFile()),
    private val command: () -> String = {
        System.getenv("REDUCTION_TAILSCALE_CLI")?.takeIf(String::isNotBlank) ?: "tailscale"
    }
) {
    private val host = ToolParam("host", "电脑在 tailnet 中的 SSH 主机名或地址")
    private val port = ToolParam("port", "SSH 端口，默认 22", jsonType = JsonType.Integer)
    private val user = ToolParam("user", "电脑 SSH 用户")
    private val hostKey = ToolParam("hostKey", "电脑 SSH 主机指纹，SHA256:…")

    val tools: List<ChatTool> = listOf(
        tool(ToolSpec("tailscale_status", "读取本机 Tailscale 登录、节点和 SSH 路由状态；不启动、不登录、不改配置。", emptyList()),
            metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.DEVICE, resources = setOf(CapabilityResource.NETWORK))) {
            val config = runCatching { configStore.read() }.getOrNull()
            val process = runCatching {
                ProcessBuilder(command(), "status", "--json").redirectErrorStream(true).start()
            }.getOrNull() ?: return@tool failure("cli_unavailable", "无法启动 tailscale 命令")
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return@tool failure("timeout", "读取 tailscale 状态超时")
            }
            if (process.exitValue() != 0) return@tool failure("tailscale_error", output.take(500))
            ToolExecution(JSONObject().put("configured", config != null).put("route", config?.json() ?: JSONObject.NULL)
                .put("tailscale", JSONObject(output)).toString())
        },
        tool(ToolSpec("tailscale_config_read", "读取本机保存的 Tailscale SSH 路由配置；不返回任何密钥。", emptyList()),
            metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.DEVICE, resources = setOf(CapabilityResource.NETWORK))) {
            val config = configStore.read() ?: return@tool ToolExecution(JSONObject().put("configured", false).toString())
            ToolExecution(JSONObject().put("configured", true).put("route", config.json()).toString())
        },
        tool(ToolSpec("tailscale_config_write",
            "保存连接电脑所用的 Tailscale SSH 路由。只写本机配置，不启动或重载 Tailscale。",
            listOf(host, port, user, hostKey)),
            metadata = CapabilityMetadata(provider = CapabilityProvider.DEVICE, resources = setOf(CapabilityResource.NETWORK))) { arguments ->
            val args = JSONObject(arguments)
            require(args.keys().asSequence().all { it in setOf("host", "port", "user", "hostKey", "summary") }) { "未知的 Tailscale 参数" }
            args.remove("summary")
            val config = TailscaleConfig.parse(args)
            configStore.write(config)
            ToolExecution(JSONObject().put("saved", true).put("route", config.json()).toString())
        }
    )

    private fun tool(spec: ToolSpec, metadata: CapabilityMetadata = CapabilityMetadata(provider = CapabilityProvider.DEVICE), action: (String) -> ToolExecution): ChatTool = object : ChatTool {
        override val metadata = metadata
        override val spec = spec
        override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution =
            runCatching { action(argumentsJson) }.getOrElse {
                failure("invalid_arguments", it.message ?: "Tailscale 操作失败")
            }
    }

    private fun failure(code: String, message: String) =
        ToolExecution(JSONObject().put("error", JSONObject().put("code", code).put("message", message)).toString(),
            status = ToolExecution.Status.FAILED, errorCode = code)
}
