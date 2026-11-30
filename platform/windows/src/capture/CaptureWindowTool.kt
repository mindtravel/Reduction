package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.stringOrNull
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.model.chat.ChatImage
import com.mindtravel.reduction.model.chat.ToolParam
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * A picture of Reduction's own window, on request: its page, rendered by a browser of this
 * machine at the size asked for. It loads the very page the desktop host serves — the running
 * build, not the files on disk — and only that page; the screen, other windows and other
 * applications are never taken. When it cannot be done, the reason is returned in words and
 * no picture is pretended.
 */
class CaptureWindowTool(
    /** The address of the running desktop host, such as http://127.0.0.1:8780/ . */
    private val baseUrl: () -> String,
    /** Where the pictures are kept; they are sent to the assistant, and the file stays too. */
    private val outputDir: File,
    private val chrome: String? = findChrome()
) : ChatTool {

    override val spec = ToolSpec(
        name = "capture_window",
        description = "截取 Reduction 自己正在运行的窗口，把画面交给主助手看：只渲染这个应用自己的页面（对话、卡片或其中一张卡片），" +
            "不截屏幕、不截别的窗口。适合核对界面在窄屏、深色和不同状态下的样子。截不到时返回原因，不给假图。",
        parameters = listOf(
            ToolParam("view", "要看的页面：stream（朗读/对话）、cards（卡片页，含子任务卡）或 card（打开某张卡片）", required = false, choices = listOf("stream", "cards", "card")),
            ToolParam("card", "view=card 时填：卡片名称，与目录中的一致", required = false),
            ToolParam("width", "宽度像素，默认 412，用于窄屏；范围 200 到 2000", required = false),
            ToolParam("height", "高度像素，默认 915；范围 200 到 2000", required = false),
            ToolParam("scale", "像素密度，默认 2；范围 1 到 3", required = false),
            ToolParam("skin", "界面皮肤：letter-paper 是手写信笺，classic 是黑色，minimal 是白色。省略时使用页面保存的皮肤", required = false, choices = listOf("letter-paper", "classic", "minimal"))
        )
    )

    private var showing: List<ChatImage> = emptyList()

    override fun pictures(): List<ChatImage> = showing.also { showing = emptyList() }

    override fun describe(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        return "截取窗口：" + (args.stringOrNull("view")?.trim().orEmpty().ifBlank { "stream" })
    }

    override fun execute(argumentsJson: String): String {
        showing = emptyList()
        val args = JSONObject(argumentsJson)
        val view = args.stringOrNull("view")?.trim().orEmpty().ifBlank { "stream" }
        if (view !in setOf("stream", "cards", "card")) return "截不了：view 只能是 stream、cards 或 card"
        val width = intArg(args, "width", 412)
        val height = intArg(args, "height", 915)
        val scale = intArg(args, "scale", 2)
        val skin = args.stringOrNull("skin")?.trim().orEmpty()
        if (width !in 200..2000 || height !in 200..2000) return "截不了：宽高要在 200 到 2000 之间"
        if (scale !in 1..3) return "截不了：scale 要在 1 到 3 之间"
        if (skin.isNotEmpty() && skin !in setOf("letter-paper", "classic", "minimal")) return "截不了：skin 只能是 letter-paper、classic 或 minimal"
        val browser = chrome ?: return "截不了：这台电脑上找不到 Chrome 或 Edge。" +
            "可用 CHROME_PATH 指定浏览器，或安装 Chrome 后重试。"
        if (!File(browser).canExecute()) return "截不了：浏览器不可执行：$browser"

        val base = baseUrl().trimEnd('/')
        val extra = if (skin.isEmpty()) "" else "&skin=" + java.net.URLEncoder.encode(skin, "UTF-8")
        val query = when (view) {
            "cards" -> "?view=cards&capture=1$extra"
            "card" -> {
                val card = args.stringOrNull("card")?.trim().orEmpty()
                if (card.isEmpty()) return "截不了：view=card 要填 card"
                "?view=card&capture=1$extra&card=" + java.net.URLEncoder.encode(card, "UTF-8")
            }
            else -> "?capture=1$extra"
        }
        val url = "$base/$query"
        // Its own server has to be up: a browser would otherwise save an error page as if it
        // were the window, and that is exactly the kind of false picture this must not hand back.
        val address = runCatching { java.net.URI(base) }.getOrNull()
            ?: return "截不了：窗口地址无效：$base"
        if (address.host !in setOf("127.0.0.1", "localhost", "::1")) {
            return "截不了：只截本机正在运行的 Reduction，不截别的地址"
        }
        val refusal = try {
            val connection = address.toURL().openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 3000
            connection.readTimeout = 3000
            connection.requestMethod = "GET"
            val code = connection.responseCode
            connection.disconnect()
            if (code in 200..399) "" else "Reduction 返回 HTTP $code"
        } catch (t: Throwable) {
            "连不上正在运行的 Reduction：${t.message ?: t.javaClass.simpleName}"
        }
        if (refusal.isNotEmpty()) return "截不了：$refusal"

        outputDir.mkdirs()
        val stamp = System.currentTimeMillis()
        val output = File(outputDir, "window-$stamp.png")
        val log = File(outputDir, "window-$stamp.log")
        val profile = File(outputDir, "profile-$stamp")
        val command = listOf(
            browser,
            "--headless=new",
            "--disable-gpu",
            "--no-sandbox",
            "--disable-dev-shm-usage",
            "--hide-scrollbars",
            "--user-data-dir=${profile.path}",
            "--force-device-scale-factor=$scale",
            "--window-size=$width,$height",
            "--timeout=6000",
            "--screenshot=${output.path}",
            url
        )
        val reason = try {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start()
            val finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                "浏览器在 $TIMEOUT_SECONDS 秒内没有返回"
            } else if (process.exitValue() != 0) {
                "浏览器退出码 ${process.exitValue()}：" + tail(log)
            } else if (!output.exists() || output.length() == 0L) {
                "浏览器没有写出图片：" + tail(log)
            } else {
                ""
            }
        } catch (t: Throwable) {
            "启动浏览器失败：${t.message ?: t.javaClass.simpleName}"
        }
        log.delete()
        profile.deleteRecursively()
        if (reason.isNotEmpty()) {
            output.delete()
            return "截不了：$reason"
        }
        if (output.length() > MAX_BYTES) {
            output.delete()
            return "截不了：图片 ${output.length() / 1024 / 1024} MB，超过 3 MB 的上限"
        }
        val bytes = runCatching { output.readBytes() }.getOrElse {
            output.delete()
            return "截不了：读不出图片：${it.message}"
        }
        showing = listOf(ChatImage("Reduction 窗口（$view）.png", "image/png", Base64.getEncoder().encodeToString(bytes)))
        return buildString {
            appendLine("截好了：${view}，${width}×${height} @${scale}x，来自正在运行的 $base")
            appendLine("文件：${output.path}")
            appendLine("只截了这个应用自己的页面；画面随后给出。")
        }.trim()
    }

    private fun intArg(args: JSONObject, name: String, fallback: Int): Int =
        args.opt(name)?.toString()?.trim()?.toIntOrNull() ?: fallback

    private fun tail(file: File): String {
        val text = runCatching { file.readText() }.getOrDefault("").trim()
        return text.lineSequence().filter { it.isNotBlank() }.toList().takeLast(4).joinToString(" ").take(600)
            .ifBlank { "没有更多说明" }
    }

    companion object {
        private const val TIMEOUT_SECONDS = 25L
        private const val MAX_BYTES = 3L * 1024 * 1024

        /** The browser this machine has, or null. A path given in CHROME_PATH wins. */
        internal fun findChrome(): String? {
            val explicit = System.getenv("CHROME_PATH")?.takeIf { it.isNotBlank() }?.let(::File)
            if (explicit != null && explicit.canExecute()) return explicit.path
            val home = File(System.getProperty("user.home"))
            val fixed = listOf(
                "/usr/bin/google-chrome", "/usr/bin/google-chrome-stable",
                "/usr/bin/chromium", "/usr/bin/chromium-browser",
                "/mnt/d/tools/chrome/chrome-linux64/chrome",
                "/mnt/c/Program Files/Google/Chrome/Application/chrome.exe",
                "/mnt/c/Program Files (x86)/Google/Chrome/Application/chrome.exe",
                "/mnt/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "/mnt/c/Program Files/Microsoft/Edge/Application/msedge.exe",
                "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
                "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"
            )
            fixed.firstOrNull { File(it).canExecute() }?.let { return it }
            // A browser downloaded for headless use, as this project's own preview does.
            val cache = File(home, ".cache")
            if (cache.isDirectory) {
                cache.walkTopDown()
                    .maxDepth(6)
                    .firstOrNull { it.isFile && it.canExecute() && (it.name == "chrome-headless-shell" || it.name == "chrome") }
                    ?.let { return it.path }
            }
            return null
        }
    }
}
