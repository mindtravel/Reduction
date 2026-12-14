package com.mindtravel.reduction.plugin.tool.zhihu

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.model.JsonType

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards
import com.mindtravel.reduction.runtime.loading.tool.StartupCardWriter
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.tool.support.IntegrationHttp
import com.mindtravel.reduction.plugin.tool.support.safeFailure
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URI
import java.net.http.HttpClient

/**
 * Read-only access to public Zhihu pages: one article by URL, or a configured public
 * RSS/Atom feed. It never signs in on its own, never writes, and never puts what it read
 * into a card. A cookie is used only when the machine already has one configured, and
 * only on the request.
 */
class ZhihuTool(
    private val config: IntegrationConfig,
    private val cards: ProgramCards,
    private val http: HttpClient? = null
) : ChatTool, StartupCardWriter {

    override val spec = ToolSpec(
        name = "zhihu",
        description = ModelText.text("tool/zhihu/description"),
        parameters = listOf(
            ToolParam("action", ModelText.text("tool/zhihu/param/action"), choices = listOf("status", "check", "hot", "read")),
            ToolParam("url", ModelText.text("tool/zhihu/param/url"), required = false),
            ToolParam("limit", ModelText.text("tool/zhihu/param/limit"), required = false, jsonType = JsonType.Integer)
        )
    )

    override fun describe(argumentsJson: String): String = when (JSONObject(argumentsJson).optString("action")) {
        "status" -> "看知乎接入状态"
        "check" -> "检查知乎连通"
        "hot" -> "读知乎订阅源"
        "read" -> "读知乎文章"
        else -> spec.name
    }

    override fun execute(argumentsJson: String): String = config.withSavedValues {
        val args = JSONObject(argumentsJson)
        when (val action = args.optString("action").trim()) {
            "status" -> status()
            "check" -> check()
            "hot" -> hot(args.optInt("limit", 10).coerceIn(1, 20))
            "read" -> read(args.optString("url").trim())
            else -> "没有生效：action 只能是 status、check、hot 或 read（收到 $action）"
        }
    }

    private fun status(): String = buildString {
        appendLine("知乎接入状态")
        appendLine("- 入口：助手工具 `zhihu`")
        appendLine("- 读取公开文章：可用（action=read，需要文章地址）")
        appendLine("- 订阅源：" + if (config.has(FEED)) "已配置（action=hot 为真实读取）" else "未配置（action=hot 为模拟模式，不发起网络请求）")
        appendLine("- 登录 Cookie：" + if (config.has(COOKIE)) "已配置（只随读取请求发送，不显示也不写入卡片）" else "未配置（只读取无需登录的公开页面）")
        appendLine("- 私有配置：" + config.fileName)
        append("这张卡只记录状态，不记录读到的账户内容或凭据。")
    }

    private fun check(): String {
        val feed = config.get(FEED)
        val target = feed.ifBlank { PUBLIC_CHECK_URL }
        val started = System.nanoTime()
        val result = try {
            val response = IntegrationHttp.get(target, http)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            val targetName = if (feed.isBlank()) "知乎公开 robots.txt" else "配置的订阅源"
            "真实连通：HTTP ${response.statusCode()}，用时 ${elapsed}ms，目标 $targetName（只做 GET，不发布、不读取账户内容）"
        } catch (t: Throwable) {
            val targetName = if (feed.isBlank()) "知乎公开 robots.txt" else "配置的订阅源"
            "真实连通失败：${safeFailure(t, listOf(feed))}，目标 $targetName（只尝试 GET，未发布）"
        }
        writeCard(result)
        return result
    }

    private fun hot(limit: Int): String {
        val feed = config.get(FEED)
        if (feed.isBlank()) {
            return "模拟：未配置 $FEED，未发起网络请求。配置后 action=hot 才会读取公开订阅源。"
        }
        val response = try {
            IntegrationHttp.get(feed, http)
        } catch (t: Throwable) {
            return "真实读取失败：${safeFailure(t, listOf(feed))}（订阅源请求未完成）"
        }
        if (response.statusCode() !in 200..299) {
            return "真实读取失败：订阅源返回 HTTP ${response.statusCode()}（内容未写入卡片）"
        }
        val items = parseFeed(response.body(), limit)
        if (items.isEmpty()) return "订阅源请求成功，但没有解析到条目（HTTP ${response.statusCode()}）。"
        writeCard("真实读取：订阅源 HTTP ${response.statusCode()}，取到 ${items.size} 条（条目内容未写入卡片）")
        return buildString {
            appendLine("知乎订阅源（${items.size} 条，内容只在本轮回答里）：")
            items.forEachIndexed { index, line -> appendLine("${index + 1}. $line") }
        }.trimEnd()
    }

    private fun read(rawUrl: String): String {
        if (rawUrl.isBlank()) return "没有生效：read 需要 url"
        val uri = runCatching { URI.create(rawUrl) }.getOrNull()
            ?: return "没有生效：文章地址格式不对"
        val host = uri.host?.lowercase().orEmpty()
        val allowed = host == DOMAIN || host.endsWith(".$DOMAIN")
        if (uri.scheme?.lowercase() !in setOf("http", "https") || !allowed) {
            return "没有生效：只接受知乎公开文章地址（$DOMAIN 或子域名）"
        }
        val cookie = config.get(COOKIE)
        if (cookie.isNotBlank() && uri.scheme?.lowercase() != "https") {
            return "没有生效：带 Cookie 读取必须使用 https 地址"
        }
        val headers = if (cookie.isBlank()) emptyMap() else mapOf("Cookie" to cookie)
        val response = try {
            IntegrationHttp.get(rawUrl, http, headers)
        } catch (t: Throwable) {
            return "真实读取失败：${safeFailure(t, listOf(cookie))}"
        }
        if (response.statusCode() !in 200..299) {
            return "真实读取失败：HTTP ${response.statusCode()}"
        }
        val document = Jsoup.parse(response.body(), rawUrl)
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.title().trim()
        val content = listOf(".Post-RichText", ".RichText", "article", ".QuestionAnswer-content")
            .firstNotNullOfOrNull { selector ->
                document.selectFirst(selector)?.takeIf { element -> element.text().isNotBlank() }
            }
        val body = content?.let { element ->
            val paragraphs = element.select("p, li, h2, h3, blockquote")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
            paragraphs.ifBlank { element.text().trim() }
        }.orEmpty()
        if (body.isBlank()) {
            return "页面已取回（HTTP ${response.statusCode()}），但没有提取到正文；可能需要登录或页面结构已变化。"
        }
        val clipped = if (body.length > MAX_TEXT) body.take(MAX_TEXT) + "\n（已截断，原文更长）" else body
        writeCard("真实读取：成功读取一篇公开文章（${title.length} 字标题，${body.length} 字正文；正文未写入卡片）")
        return "$title\n$rawUrl\n\n$clipped"
    }

    private fun parseFeed(xml: String, limit: Int): List<String> {
        val document = Jsoup.parse(xml, "", Parser.xmlParser())
        val entries = document.select("item").ifEmpty { document.select("entry") }
        return entries.take(limit).mapNotNull { entry ->
            val title = entry.selectFirst("title")?.text()?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            val link = entry.selectFirst("link")
                ?.let { it.attr("href").ifBlank { it.text() } }
                ?.trim()
                .orEmpty()
            val date = entry.selectFirst("pubDate")?.text()?.trim()
                ?: entry.selectFirst("updated")?.text()?.trim()
                ?: entry.selectFirst("published")?.text()?.trim()
            buildString {
                append(title)
                if (link.isNotEmpty()) append(" — ").append(link)
                if (!date.isNullOrEmpty()) append("（").append(date).append("）")
            }
        }
    }

    override fun writeStartupCard() = writeCard("未检查（本次启动）")

    private fun writeCard(last: String) {
        cards.write(
            CARD,
            """
            # 知乎内容读取

            这张卡是「知乎内容读取」的入口。它只记录状态，不保存读到的账户内容，也不保存 Cookie。

            ## 连通
            - 最近检查：$last
            - 检查方式：`action=check`，只对公开地址做一次 GET
            - 未配置订阅源时 `action=hot` 为模拟模式，不发起网络请求

            ## 入口
            - Windows 桌面 Worker 专用工具：`zhihu_cli`。可查知乎热榜、站内与全网搜索、直答、问题推荐及回答摘要，也可按需读取本人创作、关注和近期收藏。
            - Worker 可用 `zhihu_cli action=status` 查看版本。凭证由 CLI 管理。
            - 网页与 RSS 工具：`zhihu`
            - `action=status`：查看哪几项已配置
            - `action=check`：公开地址连通检查（不读取账户内容）
            - `action=hot`：读取 `$FEED` 的公开订阅源
            - `action=read` + `url`：读取一篇知乎公开文章

            ## 待配置
            - `$FEED`（可选）：公开 RSS/Atom 地址；不配时 `hot` 只做模拟
            - `$COOKIE`（可选）：需要登录才可见的页面用；只存本机私有配置或环境变量
            - 私有配置文件：`${config.fileName}`（权限 0600，可由用户自行创建）

            ## 边界
            - 只读：不发布、不评论、不点赞、不关注
            - 不把账户内容或凭据写入任何卡片
            """.trimIndent(),
            PURPOSE
        )
    }

    private companion object {
        const val CARD = "接入/知乎"
        const val PURPOSE = "知乎公开内容读取的入口和连通状态；不含账户内容与凭据"
        const val FEED = "ZHIHU_FEED_URL"
        const val COOKIE = "ZHIHU_COOKIE"
        const val DOMAIN = "zhihu.com"
        const val PUBLIC_CHECK_URL = "https://www.$DOMAIN/robots.txt"
        const val MAX_TEXT = 20_000
    }
}
