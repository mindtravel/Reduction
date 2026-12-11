package com.mindtravel.reduction.plugin.tool.zhihu

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One instance belongs to one conversation turn. CLI calls across turns share the same cooldown. */
class ZhihuCliTool : ChatTool {
    private var searches = 0
    private var hotRequests = 0
    private var stopped = false

    override val metadata = CapabilityMetadata(resources = setOf(CapabilityResource.PROCESS))
    override val spec: ToolSpec = declaration

    private fun arguments(action: String, input: JSONObject): List<String> {
        fun query() = input.optString("query").trim().also { require(it.isNotEmpty()) { "需要 query" } }
        fun limit(max: Int) = input.optInt("limit", minOf(10,max)).also { require(it in 1..max) { "limit 需要在 1 到 $max 之间" } }.toString()
        fun offset() = input.optLong("offset",0).also { require(it >= 0) { "offset 需要非负整数" } }.toString()
        return when (action) {
            "status" -> listOf("version")
            "hot" -> listOf("hot","--limit",limit(30))
            "search_zhihu", "search_global" -> listOf("search",action.removePrefix("search_"),"--query",query(),"--count",limit(if (action == "search_zhihu") 10 else 20))
            "answer" -> listOf("answer","--query",query(),"--model",input.optString("model","zhida-fast-1p5"))
            "recommend" -> buildList {
                addAll(listOf("question","recommend","--count",limit(20)))
                if (input.has("query")) addAll(listOf("--query",query()))
            }
            "question_answers" -> {
                val url = input.optString("url").trim()
                require(url.matches(Regex("""https://(?:www\.)?zhihu\.com/question/[0-9]+/?"""))) { "需要知乎问题链接" }
                listOf("question","answers","--question-url",url,"--limit",limit(50),"--offset",offset())
            }
            "my_contents" -> listOf("me","contents","--type",input.optString("type","all"),"--sort",input.optString("sort","ts"),
                "--order",input.optString("order","desc"),"--offset",offset(),"--limit",limit(50))
            "my_followees" -> listOf("me","followees","--offset",offset(),"--limit",limit(50))
            "my_favorites" -> listOf("me","favorites","recent","--limit",limit(50))
            else -> throw IllegalArgumentException("未知的知乎 CLI 操作")
        }
    }

    override fun execute(argumentsJson: String): String {
        val input = JSONObject(argumentsJson)
        val action = input.getString("action")
        val args = arguments(action,input)
        val exe = executable() ?: return "未找到知乎官方 CLI，请在本机运行官方 Skill 的 setup 脚本。"
        return synchronized(gate) {
            if (action != "status") {
                if (stopped) return "本轮知乎 CLI 调用已停止，请先处理上一次服务错误。"
                if (action == "hot" && hotRequests >= 1) return "本轮已读取一次热榜。"
                if (action.startsWith("search_") && searches >= 4) return "本轮已调用四次搜索。"
                if (action == "hot") hotRequests++
                if (action.startsWith("search_")) searches++
            }
            val (code, output) = serializedCall { call(exe, args) }
            val json = runCatching { JSONObject(output) }.getOrNull()
            val limited = json?.optInt("Code",0) in setOf(30001,30002)
            if (code != 0 || json?.optBoolean("ok",true) == false || limited) {
                if (action != "status" && (code in setOf(3,4,7) || limited)) stopped = true
                return output.ifBlank { "知乎 CLI 退出码 $code" }
            }
            output
        }
    }

    private fun call(exe: File, args: List<String>): Pair<Int,String> {
        val builder = ProcessBuilder(listOf(exe.absolutePath) + args).redirectErrorStream(true)
        builder.environment().remove("REDUCTION_TASK_MODEL_API")
        val process = builder.start()
        process.outputStream.close()
        try {
            val output = CompletableFuture.supplyAsync {
                process.inputStream.use { stream ->
                    val bytes = stream.readNBytes(MAX_BYTES + 1)
                    if (bytes.size > MAX_BYTES) process.destroyForcibly()
                    bytes
                }
            }
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                return 5 to "知乎 CLI 响应超时。"
            }
            val bytes = output.get(5,TimeUnit.SECONDS)
            if (bytes.size > MAX_BYTES) return 1 to "知乎 CLI 返回内容过大，请缩小查询范围。"
            return process.exitValue() to bytes.toString(Charsets.UTF_8).trim()
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private companion object {
        private val declaration by lazy {
            val resource = requireNotNull(ZhihuCliTool::class.java.getResourceAsStream("/plugins/zhihu-cli-tool.json"))
            resource.bufferedReader(Charsets.UTF_8).use { ToolSpec.fromDeclaration(JSONObject(it.readText())) }
        }

        const val MAX_BYTES = 4 * 1024 * 1024
        val gate = Any()
        // Different workers have different JVMs. The lock covers the request and the cooldown.
        fun serializedCall(call: () -> Pair<Int, String>): Pair<Int, String> {
            val directory = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir"), "Reduction")
            Files.createDirectories(directory.toPath())
            return RandomAccessFile(File(directory, "zhihu-cli.request.lock"), "rw").use { file ->
                file.channel.lock().use {
                    if (file.length() == 8L) {
                        val wait = (file.readLong() + 1000 - System.currentTimeMillis()).coerceIn(0,1000)
                        if (wait > 0) Thread.sleep(wait)
                    }
                    try { call() } finally {
                        file.seek(0)
                        file.writeLong(System.currentTimeMillis())
                    }
                }
            }
        }

        fun executable(): File? {
            val os = System.getProperty("os.name").lowercase()
            val name = if (os.startsWith("windows")) "zhihu-cli.exe" else "zhihu-cli"
            val home = System.getenv("ZHIHU_CLI_HOME")?.takeIf(String::isNotBlank)?.let(::File) ?: when {
                os.startsWith("windows") -> File(System.getenv("LOCALAPPDATA"),"ZhihuCLI")
                os.startsWith("mac") -> File(System.getProperty("user.home"),"Library/Application Support/zhihu-cli")
                else -> File(System.getenv("XDG_DATA_HOME") ?: File(System.getProperty("user.home"),".local/share").path,"zhihu-cli")
            }
            val paths = listOf(File(home,"current/$name")) + System.getenv("PATH").orEmpty()
                .split(File.pathSeparatorChar).filter(String::isNotBlank).map { File(it,name) }
            return paths.firstOrNull { it.isAbsolute && it.isFile && it.canExecute() }
        }
    }
}
