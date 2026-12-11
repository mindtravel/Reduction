package com.mindtravel.reduction.plugin.tool.wechat

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.model.JsonType

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards
import com.mindtravel.reduction.runtime.loading.tool.StartupCardWriter
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.tool.support.IntegrationHttp
import com.mindtravel.reduction.plugin.tool.support.flag
import com.mindtravel.reduction.plugin.tool.support.parseEndpoint
import com.mindtravel.reduction.plugin.tool.support.probeTcp
import com.mindtravel.reduction.plugin.tool.support.safeFailure
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import java.net.URLEncoder
import java.net.http.HttpClient

/**
 * One-way notification to WeChat. It knows the group-robot webhook, ServerChan, and a
 * generic JSON webhook. Sending is off by default: `notify` only builds the payload
 * unless the caller says confirm=true and this machine has WECHAT_ALLOW_SEND=1.
 * A connectivity check only opens a TCP connection; it never posts.
 */
class WeChatTool(
    private val config: IntegrationConfig,
    private val cards: ProgramCards,
    private val http: HttpClient? = null
) : ChatTool, StartupCardWriter {

    override val spec = ToolSpec(
        name = "wechat",
        description = ModelText.text("tool/wechat/description"),
        parameters = listOf(
            ToolParam("action", ModelText.text("tool/wechat/param/action"), choices = listOf("status", "check", "notify")),
            ToolParam("text", ModelText.text("tool/wechat/param/text"), required = false),
            ToolParam("title", ModelText.text("tool/wechat/param/title"), required = false),
            ToolParam("confirm", ModelText.text("tool/wechat/param/confirm"), required = false, jsonType = JsonType.Boolean)
        )
    )

    override fun describe(argumentsJson: String): String = when (JSONObject(argumentsJson).optString("action")) {
        "status" -> "看微信通知状态"
        "check" -> "检查微信通知连通"
        "notify" -> "准备微信通知"
        else -> spec.name
    }

    override fun execute(argumentsJson: String): String = config.withSavedValues {
        val args = JSONObject(argumentsJson)
        when (val action = args.optString("action").trim()) {
            "status" -> status()
            "check" -> check()
            "notify" -> notify(args)
            else -> "没有生效：action 只能是 status、check 或 notify（收到 $action）"
        }
    }

    private fun status(): String = buildString {
        appendLine("微信单向通知状态")
        appendLine("- 入口：助手工具 `wechat`")
        appendLine("- webhook：" + if (config.has(WEBHOOK)) "已配置（${kindOf(config.get(WEBHOOK))}）" else "未配置（check 与 notify 均为模拟模式）")
        appendLine("- 发送开关：" + if (config.get(ALLOW_SEND) == "1") "已允许（仍需 notify 的 confirm=true）" else "未允许（notify 永远只模拟）")
        appendLine("- 私有配置：" + config.fileName)
        appendLine("- 凭据只在本机配置或环境变量里，不显示，也不写入卡片。")
        append("这张卡不保存任何通知内容。")
    }

    private fun check(): String {
        val url = config.get(WEBHOOK)
        if (url.isBlank()) {
            val result = "模拟：未配置 $WEBHOOK，未发起网络连接"
            writeCard(result)
            return result
        }
        val endpoint = try {
            parseEndpoint(url)
        } catch (t: Throwable) {
            val result = "真实连通失败：${safeFailure(t, listOf(url))}"
            writeCard(result)
            return result
        }
        val reach = probeTcp(endpoint)
        val result = if (reach.reachable) {
            "真实连通：${reach.detail}（只连接，未推送）"
        } else {
            "真实连通失败：${reach.detail}（只连接，未推送）"
        }
        writeCard(result)
        return result
    }

    private fun notify(args: JSONObject): String {
        val text = args.optString("text").trim()
        if (text.isEmpty()) return "没有生效：notify 需要 text"
        val url = config.get(WEBHOOK)
        if (url.isBlank()) {
            return "模拟：未配置 $WEBHOOK，未发送。"
        }
        val endpoint = try {
            parseEndpoint(url)
        } catch (t: Throwable) {
            return "没有生效：${safeFailure(t, listOf(url))}"
        }
        val title = args.optString("title").trim().ifEmpty { "Reduction 通知" }
        val payload = payload(url, title, text)
        if (!args.flag("confirm")) {
            return "模拟：未发送（confirm 未置 true）。目标 ${endpoint.host}，正文 ${text.length} 字，" +
                "将要提交 ${payload.second.toByteArray(Charsets.UTF_8).size} 字节。"
        }
        if (config.get(ALLOW_SEND) != "1") {
            return "未发送：需要本机私有配置 $ALLOW_SEND=1（当前只在模拟）。目标 ${endpoint.host}。"
        }
        val headers = if (config.has(TOKEN)) mapOf("Authorization" to "Bearer " + config.get(TOKEN)) else emptyMap()
        val response = try {
            IntegrationHttp.post(url, payload.second, payload.first, http, headers)
        } catch (t: Throwable) {
            return "真实推送失败：${safeFailure(t, listOf(url, config.get(TOKEN)))}（未确认送达）"
        }
        val result = "真实推送：HTTP ${response.statusCode()}（目标 ${endpoint.host}；内容未写入卡片）"
        writeCard(result)
        return result
    }

    /** The kind of endpoint and the body it expects. */
    private fun payload(url: String, title: String, text: String): Pair<String, String> =
        when (kindOf(url)) {
            "wecom" -> "application/json; charset=utf-8" to
                JSONObject().put("msgtype", "text").put("text", JSONObject().put("content", text)).toString()
            "serverchan" -> "application/x-www-form-urlencoded; charset=utf-8" to
                ("title=" + URLEncoder.encode(title, "UTF-8") + "&desp=" + URLEncoder.encode(text, "UTF-8"))
            else -> "application/json; charset=utf-8" to
                JSONObject().put("title", title).put("text", text).put("content", text).toString()
        }

    private fun kindOf(url: String): String = when {
        url.contains("qyapi.weixin.qq.com") && url.contains("/cgi-bin/webhook/send") -> "企业微信群机器人"
        url.contains("sctapi.ftqq.com") || url.contains("serverchan", ignoreCase = true) -> "ServerChan"
        else -> "通用 JSON webhook"
    }

    override fun writeStartupCard() = writeCard("未检查（本次启动）")

    private fun writeCard(last: String) {
        cards.write(
            CARD,
            """
            # 微信单向通知

            这张卡是「微信单向通知」的入口。它只记录状态，不保存通知内容，也不保存 webhook 里的密钥。

            ## 连通
            - 最近检查：$last
            - 检查方式：`action=check` 只建立 TCP 连接，不 POST、不推送
            - 发送默认关闭：`action=notify` 不带 confirm=true 时只做模拟

            ## 入口
            - 助手工具：`wechat`
            - `action=status`：查看 webhook 是否配置、发送开关是否允许
            - `action=check`：TCP 连通检查（未推送）
            - `action=notify` + `text`：默认模拟；`confirm=true` 且 `$ALLOW_SEND=1` 才真正 POST

            ## 待配置
            - `$WEBHOOK`（必填）：企业微信群机器人、ServerChan 或通用 JSON webhook 地址
            - `$TOKEN`（可选）：通用 webhook 的 Bearer token
            - `$ALLOW_SEND`（可选）：填 `1` 才允许真实发送；不填则始终模拟
            - 私有配置文件：`${config.fileName}`（权限 0600，可由用户自行创建）

            ## 边界
            - 单向通知：不读取微信消息、不回复、不拉群、不发布
            - 不把通知内容或凭据写入卡片
            """.trimIndent(),
            PURPOSE
        )
    }

    private companion object {
        const val CARD = "接入/微信通知"
        const val PURPOSE = "微信单向通知的入口和连通状态；不含通知内容与凭据"
        const val WEBHOOK = "WECHAT_WEBHOOK_URL"
        const val TOKEN = "WECHAT_WEBHOOK_TOKEN"
        const val ALLOW_SEND = "WECHAT_ALLOW_SEND"
    }
}
