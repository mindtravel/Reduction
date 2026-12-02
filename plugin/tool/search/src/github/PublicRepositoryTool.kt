package com.mindtravel.reduction.plugin.tool.search.github

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Read-only public GitHub API, without the user's Git or GitHub credentials. */
class PublicRepositoryTool(private val cancellation: CancelSignal, private val http: OkHttpClient = client) : ChatTool {
    override val spec = ToolSpec("github_repository", "搜索公开 GitHub 仓库，读取 README，或按资源类型核对上游原始资料。", listOf(
        ToolParam("query", "搜索公开仓库的关键词，与 repo 二选一", required = false),
        ToolParam("repo", "公开仓库 owner/repo，与 query 二选一；省略 resource 时读取 README", required = false),
        ToolParam("resource", "issues、pulls 分页列出全部状态的 Issue、PR，条目的 status 区分草稿和已合并；pull 按编号读取单个 PR", false, listOf("repository","file","issues","pulls","pull","commit","release")),
        ToolParam("path", "file 的仓库内文件路径", false),
        ToolParam("ref", "file 的分支、标签或提交；后续页使用首页返回的固定提交。commit 查询填写提交 SHA", false),
        ToolParam("number", "pull 的 PR 编号", false, jsonType = JsonType.Integer),
        ToolParam("tag", "release 的发布标签", false),
        ToolParam("page", "页码从 0 开始。清单按 nextPage 续读，直至为 null（空页也可能有下一页）；正文页数见 pages", false, jsonType = JsonType.Integer)
    ))

    override fun execute(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        for (key in args.keySet().toList()) if (args.isNull(key)) args.remove(key)
        val repo = args.optString("repo").trim()
        val query = args.optString("query").trim()
        require(repo.isEmpty() != query.isEmpty()) { "请选择 query 或 repo" }
        if (repo.isNotEmpty()) require(repo.matches(Regex("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+")) && repo.substringAfter('/') !in listOf(".", "..")) { "需要公开仓库 owner/repo" }
        if (args.has("resource")) {
            require(repo.isNotEmpty()) { "精确查询需要 repo" }
            return PublicRepositorySource(http, cancellation).read(repo, args)
        }
        require(listOf("path","ref","number","tag","page").none(args::has)) { "请填写相应的 resource 类型" }
        val url = "https://api.github.com".toHttpUrl().newBuilder()
        if (repo.isEmpty()) {
            require(query.length <= 256)
            url.addPathSegments("search/repositories").addQueryParameter("q", query).addQueryParameter("per_page", "5")
        } else {
            url.addPathSegments("repos/$repo/readme")
        }
        val request = Request.Builder().url(url.build()).header("User-Agent","Reduction")
            .header("Accept", if (repo.isEmpty()) "application/vnd.github+json" else "application/vnd.github.raw+json").build()
        val call = http.newCall(request)
        return cancellation.onCancel(call::cancel).use {
            call.execute().use { response ->
                check(response.isSuccessful) { "GitHub HTTP ${response.code}" }
                val body = requireNotNull(response.body)
                if (repo.isEmpty()) {
                    val items = JSONObject(body.string()).getJSONArray("items")
                    (0 until items.length()).joinToString("\n") { i ->
                        val item = items.getJSONObject(i)
                        item.getString("html_url") + " " + item.optString("description")
                    }.ifEmpty { "未找到匹配仓库" }
                } else {
                    val source = body.charStream()
                    val excerpt = StringBuilder()
                    val buffer = CharArray(2048)
                    while (excerpt.length < 24000) {
                        val count = source.read(buffer, 0, minOf(buffer.size, 24000 - excerpt.length))
                        if (count < 0) break
                        excerpt.append(buffer, 0, count)
                    }
                    val suffix = if (source.read() >= 0) "\n（正文过长，仅展示前 24000 字符）" else ""
                    "https://github.com/$repo#readme\n$excerpt$suffix"
                }
            }
        }
    }

    override fun executeWithOutcome(argumentsJson: String): com.mindtravel.reduction.runtime.loading.tool.ToolExecution {
        val text = execute(argumentsJson)
        val args = JSONObject(argumentsJson)
        val repo = if (args.isNull("repo")) "" else args.getString("repo").trim()
        val receipts = if (repo.isNotEmpty()) {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
            listOf(com.mindtravel.reduction.runtime.loading.tool.ToolReceipt("source",text.substringBefore('\n'),hash))
        } else text.lineSequence().map { it.substringBefore(' ') }.filter { it.startsWith("https://github.com/") }
            .map { com.mindtravel.reduction.runtime.loading.tool.ToolReceipt("search",it) }.toList()
        return com.mindtravel.reduction.runtime.loading.tool.ToolExecution(text, receipts = receipts)
    }

    companion object {
        private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    }
}
