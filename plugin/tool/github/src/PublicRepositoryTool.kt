package com.mindtravel.reduction.plugin.tool.github

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.*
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
    override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, resources = setOf(CapabilityResource.NETWORK))
    override val spec = ToolSpec("github_repository", ModelText.text("tool/github_repository/description"), listOf(
        ToolParam("query", ModelText.text("tool/github_repository/param/query"), required = false),
        ToolParam("repo", ModelText.text("tool/github_repository/param/repo"), required = false),
        ToolParam("resource", ModelText.text("tool/github_repository/param/resource"), false, listOf("repository","file","issues","pulls","pull","commit","release")),
        ToolParam("path", ModelText.text("tool/github_repository/param/path"), false),
        ToolParam("ref", ModelText.text("tool/github_repository/param/ref"), false),
        ToolParam("number", ModelText.text("tool/github_repository/param/number"), false, jsonType = JsonType.Integer),
        ToolParam("tag", ModelText.text("tool/github_repository/param/tag"), false),
        ToolParam("page", ModelText.text("tool/github_repository/param/page"), false, jsonType = JsonType.Integer)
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
        val url = GitHubHosts.API.toHttpUrl().newBuilder()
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
                    "${GitHubHosts.WEB}/$repo#readme\n$excerpt$suffix"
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
        } else text.lineSequence().map { it.substringBefore(' ') }.filter { it.startsWith(GitHubHosts.WEB + "/") }
            .map { com.mindtravel.reduction.runtime.loading.tool.ToolReceipt("search",it) }.toList()
        return com.mindtravel.reduction.runtime.loading.tool.ToolExecution(text, receipts = receipts)
    }

    companion object {
        private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    }
}
