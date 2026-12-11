package com.mindtravel.reduction.plugin.tool.email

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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.net.http.HttpClient
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Email as an outbound interface: a generic HTTPS mail API, or SMTP. A check performs
 * the protocol handshake but stops before any message is sent. `send` is guarded by
 * confirm=true and EMAIL_ALLOW_SEND=1. Mail bodies never enter a card.
 */
class EmailTool(
    private val config: IntegrationConfig,
    private val cards: ProgramCards,
    private val http: HttpClient? = null
) : ChatTool, StartupCardWriter {

    override val spec = ToolSpec(
        name = "email",
        description = ModelText.text("tool/email/description"),
        parameters = listOf(
            ToolParam("action", ModelText.text("tool/email/param/action"), choices = listOf("status", "check", "draft", "send")),
            ToolParam("to", ModelText.text("tool/email/param/to"), required = false),
            ToolParam("subject", ModelText.text("tool/email/param/subject"), required = false),
            ToolParam("text", ModelText.text("tool/email/param/text"), required = false),
            ToolParam("confirm", ModelText.text("tool/email/param/confirm"), required = false, jsonType = JsonType.Boolean)
        )
    )

    override fun describe(argumentsJson: String): String = when (JSONObject(argumentsJson).optString("action")) {
        "status" -> "看邮件接口状态"
        "check" -> "检查邮件接口连通"
        "draft" -> "预览邮件"
        "send" -> "准备邮件"
        else -> spec.name
    }

    override fun execute(argumentsJson: String): String = config.withSavedValues {
        val args = JSONObject(argumentsJson)
        when (val action = args.optString("action").trim()) {
            "status" -> status()
            "check" -> check()
            "draft" -> draft(args)
            "send" -> send(args)
            else -> "没有生效：action 只能是 status、check、draft 或 send（收到 $action）"
        }
    }

    private fun status(): String = buildString {
        appendLine("邮件接口状态")
        appendLine("- 入口：助手工具 `email`")
        if (config.has(API_URL)) {
            appendLine("- 发送方式：通用 HTTPS 邮件 API（已配置）")
        } else if (config.has(SMTP_HOST)) {
            appendLine("- 发送方式：SMTP ${securityMode()}（已配置）")
            appendLine("- SMTP 服务器：" + config.get(SMTP_HOST) + ":" + smtpPort())
            appendLine("- 账号：" + if (config.has(SMTP_USER)) "已配置" else "未配置")
        } else {
            appendLine("- 发送方式：未配置（check/draft 为模拟模式）")
        }
        appendLine("- 默认收件人：" + if (config.has(SMTP_TO)) "已配置" else "未配置")
        appendLine("- 发送开关：" + if (config.get(ALLOW_SEND) == "1") "已允许（仍需 confirm=true）" else "未允许（send 只模拟）")
        appendLine("- 私有配置：" + config.fileName)
        append("凭据与邮件正文不写入卡片。")
    }

    private fun check(): String {
        val result = when {
            config.has(API_URL) -> {
                val endpoint = try {
                    parseEndpoint(config.get(API_URL))
                } catch (t: Throwable) {
                    val message = "真实连通失败：${safeFailure(t, listOf(config.get(API_URL)))}"
                    writeCard(message)
                    return message
                }
                val reach = probeTcp(endpoint)
                if (reach.reachable) "真实连通：${reach.detail}（HTTPS API 只连接，未发信）"
                else "真实连通失败：${reach.detail}（未发信）"
            }
            config.has(SMTP_HOST) -> try {
                SmtpConnection(
                    host = config.get(SMTP_HOST),
                    port = smtpPort(),
                    security = securityMode(),
                    user = config.get(SMTP_USER),
                    password = config.get(SMTP_PASSWORD)
                ).use { connection ->
                    connection.connect(auth = config.has(SMTP_USER) && config.has(SMTP_PASSWORD))
                    "真实连通：SMTP 握手成功（${securityMode()}，${config.get(SMTP_HOST)}:${smtpPort()}；未发信）"
                }
            } catch (t: Throwable) {
                "真实连通失败：${safeFailure(t, listOf(config.get(SMTP_PASSWORD)))}（未发信）"
            }
            else -> "模拟：未配置 $SMTP_HOST 或 $API_URL，未发起网络连接"
        }
        writeCard(result)
        return result
    }

    private fun draft(args: JSONObject): String {
        val recipients = recipients(args.optString("to"))
        if (recipients.isEmpty()) return "没有生效：需要 to，或先配置 $SMTP_TO"
        val subject = args.optString("subject").trim().ifEmpty { "Reduction 邮件" }
        val text = args.optString("text")
        return buildString {
            appendLine("邮件预览（未发送）")
            appendLine("- 收件人：${recipients.joinToString(", ")}")
            appendLine("- 主题：$subject")
            appendLine("- 正文：${text.length} 字")
            appendLine("- 发送方式：" + when {
                config.has(API_URL) -> "HTTPS API"
                config.has(SMTP_HOST) -> "SMTP ${securityMode()}"
                else -> "未配置（模拟）"
            })
            append("- 真正发送需要 confirm=true 且 $ALLOW_SEND=1")
        }
    }

    private fun send(args: JSONObject): String {
        val recipients = recipients(args.optString("to"))
        if (recipients.isEmpty()) return "没有生效：需要 to，或先配置 $SMTP_TO"
        val subject = args.optString("subject").trim().ifEmpty { "Reduction 邮件" }
        val text = args.optString("text")
        if (text.isBlank()) return "没有生效：send 需要 text"
        val backend = when {
            config.has(API_URL) -> "HTTPS API"
            config.has(SMTP_HOST) -> "SMTP"
            else -> ""
        }
        if (backend.isEmpty()) {
            return "模拟：未配置 $API_URL 或 $SMTP_HOST，未发送（正文 ${text.length} 字）。"
        }
        if (!args.flag("confirm")) {
            return "模拟：未发送（confirm 未置 true）。方式 $backend，收件人 ${recipients.size} 个，正文 ${text.length} 字。"
        }
        if (config.get(ALLOW_SEND) != "1") {
            return "未发送：需要本机私有配置 $ALLOW_SEND=1（当前只在模拟）。方式 $backend。"
        }
        val result = if (config.has(API_URL)) sendViaApi(recipients, subject, text) else sendViaSmtp(recipients, subject, text)
        writeCard(result)
        return result
    }

    private fun sendViaApi(recipients: List<String>, subject: String, text: String): String {
        val from = config.get(SMTP_FROM).ifBlank { config.get(SMTP_USER) }
        val body = JSONObject()
            .put("from", from)
            .put("to", JSONArray(recipients))
            .put("subject", subject)
            .put("text", text)
            .toString()
        val headers = if (config.has(API_TOKEN)) mapOf("Authorization" to "Bearer " + config.get(API_TOKEN)) else emptyMap()
        return try {
            val response = IntegrationHttp.post(config.get(API_URL), body, "application/json; charset=utf-8", http, headers)
            "真实发送：HTTP ${response.statusCode()}（收件人 ${recipients.size} 个；正文未写入卡片）"
        } catch (t: Throwable) {
            "真实发送失败：${safeFailure(t, listOf(config.get(API_URL), config.get(API_TOKEN)))}（未确认送达）"
        }
    }

    private fun sendViaSmtp(recipients: List<String>, subject: String, text: String): String {
        val from = config.get(SMTP_FROM).ifBlank { config.get(SMTP_USER) }
        if (from.isBlank()) return "未发送：需要 SMTP_FROM 或 SMTP_USER"
        return try {
            SmtpConnection(
                host = config.get(SMTP_HOST),
                port = smtpPort(),
                security = securityMode(),
                user = config.get(SMTP_USER),
                password = config.get(SMTP_PASSWORD)
            ).use { connection ->
                connection.connect(auth = config.has(SMTP_USER) && config.has(SMTP_PASSWORD))
                connection.send(from, recipients, mimeMessage(from, recipients, subject, text))
            }
            "真实发送：SMTP 已接收（收件人 ${recipients.size} 个；正文未写入卡片）"
        } catch (t: Throwable) {
            "真实发送失败：${safeFailure(t, listOf(config.get(SMTP_PASSWORD)))}（未确认送达）"
        }
    }

    private fun recipients(raw: String): List<String> =
        raw.split(',', ';', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { config.get(SMTP_TO).split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() } }
            .distinct()

    private fun smtpPort(): Int {
        config.get(SMTP_PORT).toIntOrNull()?.takeIf { it in 1..65535 }?.let { return it }
        return if (securityMode() == "ssl") 465 else 587
    }

    private fun securityMode(): String {
        val configured = config.get(SMTP_SECURITY).lowercase()
        if (configured in setOf("ssl", "starttls", "none")) return configured
        return if (config.get(SMTP_PORT).toIntOrNull() == 465) "ssl" else "starttls"
    }

    private fun mimeMessage(from: String, recipients: List<String>, subject: String, text: String): String {
        val body = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8)).chunked(76).joinToString("\n")
        val encodedSubject = if (subject.all { it.code < 128 }) oneLine(subject) else
            "=?UTF-8?B?" + Base64.getEncoder().encodeToString(oneLine(subject).toByteArray(Charsets.UTF_8)) + "?="
        return buildString {
            appendLine("From: " + oneLine(from))
            appendLine("To: " + recipients.joinToString(", ") { oneLine(it) })
            appendLine("Subject: $encodedSubject")
            appendLine("Date: " + DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now()))
            appendLine("MIME-Version: 1.0")
            appendLine("Content-Type: text/plain; charset=UTF-8")
            appendLine("Content-Transfer-Encoding: base64")
            appendLine()
            append(body)
        }.replace("\n", "\r\n")
    }

    private fun oneLine(text: String): String = text.replace(Regex("[\\r\\n]+"), " ").trim()

    override fun writeStartupCard() = writeCard("未检查（本次启动）")

    private fun writeCard(last: String) {
        cards.write(
            CARD,
            """
            # 邮件接口

            这张卡是「邮件接口」的入口。它只记录状态，不保存邮件正文，也不保存密码或 token。

            ## 连通
            - 最近检查：$last
            - 检查方式：`action=check` 只做 TCP 连接或 SMTP 握手，在 DATA 之前停止
            - 发送默认关闭：`action=send` 不带 confirm=true 时只做模拟

            ## 入口
            - 助手工具：`email`
            - `action=status`：查看发送方式和发送开关
            - `action=check`：HTTPS API 的 TCP 检查，或 SMTP 握手（未发信）
            - `action=draft` + `to` / `subject` / `text`：只生成预览
            - `action=send`：默认模拟；`confirm=true` 且 `$ALLOW_SEND=1` 才真正发送

            ## 待配置
            - 方式一（HTTPS API）：`$API_URL`，可选 `$API_TOKEN`
            - 方式二（SMTP）：`$SMTP_HOST`、`$SMTP_PORT`、`$SMTP_SECURITY`（starttls/ssl/none）、
              `$SMTP_USER`、`$SMTP_PASSWORD`、`$SMTP_FROM`、`$SMTP_TO`
            - 发送开关：`$ALLOW_SEND=1`；不填则始终模拟
            - 私有配置文件：`${config.fileName}`（权限 0600，可由用户自行创建）

            ## 边界
            - 这是外发接口，不读取邮箱、不回复、不群发、不发布
            - 不把邮件正文或凭据写入卡片
            """.trimIndent(),
            PURPOSE
        )
    }

    private companion object {
        const val CARD = "接入/邮件"
        const val PURPOSE = "邮件接口的入口和连通状态；不含邮件内容与凭据"
        const val API_URL = "EMAIL_API_URL"
        const val API_TOKEN = "EMAIL_API_TOKEN"
        const val SMTP_HOST = "SMTP_HOST"
        const val SMTP_PORT = "SMTP_PORT"
        const val SMTP_SECURITY = "SMTP_SECURITY"
        const val SMTP_USER = "SMTP_USER"
        const val SMTP_PASSWORD = "SMTP_PASSWORD"
        const val SMTP_FROM = "SMTP_FROM"
        const val SMTP_TO = "SMTP_TO"
        const val ALLOW_SEND = "EMAIL_ALLOW_SEND"
    }
}

/** A deliberately small SMTP client: connect, optional STARTTLS, AUTH LOGIN, then send. */
private class SmtpConnection(
    private val host: String,
    private val port: Int,
    private val security: String,
    private val user: String,
    private val password: String
) : AutoCloseable {

    private var socket: Socket
    private var input: BufferedReader
    private var output: BufferedWriter

    init {
        socket = openSocket()
        input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        output = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
    }

    private fun openSocket(): Socket {
        val timeout = 8_000
        if (security == "ssl") {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket() as SSLSocket
            ssl.connect(InetSocketAddress(host, port), timeout)
            ssl.soTimeout = 12_000
            ssl.startHandshake()
            return ssl
        }
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), timeout)
        plain.soTimeout = 12_000
        return plain
    }

    fun connect(auth: Boolean) {
        requireCode(readReply(), "220", "连接")
        ehlo()
        if (security == "starttls") startTls()
        if (auth) login()
    }

    private fun ehlo() {
        requireCode(command("EHLO reduction"), "250", "EHLO")
    }

    private fun startTls() {
        requireCode(command("STARTTLS"), "220", "STARTTLS")
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(socket, host, port, true) as SSLSocket
        ssl.soTimeout = 12_000
        ssl.startHandshake()
        socket = ssl
        input = ssl.getInputStream().bufferedReader(Charsets.UTF_8)
        output = ssl.getOutputStream().bufferedWriter(Charsets.UTF_8)
        ehlo()
    }

    private fun login() {
        if (user.isBlank() || password.isBlank()) return
        requireCode(command("AUTH LOGIN"), "334", "AUTH LOGIN")
        requireCode(command(encode(user)), "334", "用户名")
        requireCode(command(encode(password)), "235", "密码")
    }

    fun send(from: String, recipients: List<String>, message: String) {
        requireCode(command("MAIL FROM:<$from>"), "250", "MAIL FROM")
        for (recipient in recipients) {
            val reply = command("RCPT TO:<$recipient>")
            if (!reply.startsWith("250") && !reply.startsWith("251")) {
                throw IllegalStateException("SMTP RCPT TO 失败：" + firstLine(reply))
            }
        }
        requireCode(command("DATA"), "354", "DATA")
        writeRaw(dotStuff(message) + "\r\n.\r\n")
        requireCode(readReply(), "250", "DATA 结束")
        runCatching { command("QUIT") }
    }

    private fun command(line: String): String {
        writeRaw(line + "\r\n")
        return readReply()
    }

    private fun writeRaw(text: String) {
        output.write(text)
        output.flush()
    }

    private fun readReply(): String {
        val lines = mutableListOf<String>()
        while (true) {
            val line = input.readLine() ?: break
            lines += line
            if (line.length < 4 || line[3] != '-') break
        }
        return lines.joinToString("\n")
    }

    private fun requireCode(reply: String, code: String, step: String) {
        if (!reply.startsWith(code)) throw IllegalStateException("SMTP $step 失败：" + firstLine(reply))
    }

    private fun firstLine(reply: String): String = reply.lineSequence().firstOrNull()?.take(160).orEmpty()

    private fun encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun dotStuff(message: String): String =
        message.split("\r\n").joinToString("\r\n") { line -> if (line.startsWith(".")) "." + line else line }

    override fun close() {
        runCatching { if (!socket.isClosed) { output.write("QUIT\r\n"); output.flush() } }
        runCatching { socket.close() }
    }
}
