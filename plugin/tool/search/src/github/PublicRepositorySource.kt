package com.mindtravel.reduction.plugin.tool.search.github

import com.mindtravel.reduction.runtime.api.text.TextPages

import com.mindtravel.reduction.runtime.api.CancelSignal
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant

/** Reads a public GitHub resource. The first line is the source used by the tool receipt. */
internal class PublicRepositorySource(http: OkHttpClient, private val cancellation: CancelSignal) {
    private val http = http.newBuilder().followRedirects(false).build()
    private val sha = Regex("[0-9a-fA-F]{40}")
    private val api = "https://api.github.com".toHttpUrl()
    private val web = "https://github.com".toHttpUrl()
    private val nextLink = Regex("""<[^>]+>\s*;\s*rel\s*=\s*"next"(?=\s*[,;]|\s*$)""", RegexOption.IGNORE_CASE)

    fun read(repo: String, args: JSONObject): String {
        val kind = args.getString("resource")
        val fields = when (kind) {
            "file" -> setOf("path","ref","page")
            "pull" -> setOf("number","page")
            "issues", "pulls" -> setOf("page")
            "commit" -> setOf("ref","page")
            "release" -> setOf("tag","page")
            "repository" -> emptySet()
            else -> error("未知的 GitHub 资料类型")
        }
        require((args.keySet() - setOf("repo","resource","query") - fields).isEmpty()) { "参数与资料类型不匹配" }
        val page = integer(args, "page", 0)
        require(page >= 0) { "页码从 0 开始" }
        val root = api.newBuilder().addPathSegment("repos").addPathSegments(repo).build()
        val link = web.newBuilder().addPathSegments(repo)
        if (kind == "issues" || kind == "pulls") return listPage(root, link.build(), kind, page)
        if (kind == "file") {
            val path = args.getString("path")
            val parts = path.split('/')
            require(path.length in 1..1024 && parts.all { validSegment(it) }) { "需要仓库内的文件路径" }
            val ref = args.optString("ref", "HEAD")
            require(validRef(ref)) { "无效版本" }
            require(page == 0 || sha.matches(ref)) { "续读文件请使用首页的固定提交" }
            val rev = if (sha.matches(ref)) ref.lowercase() else {
                val endpoint = root.newBuilder().addPathSegment("commits").addPathSegment(ref).build()
                fetch(endpoint,"application/vnd.github.sha",128).body.trim().also { require(sha.matches(it)) { "未取得固定提交" } }
            }
            val file = root.newBuilder().addPathSegment("contents")
            link.addPathSegment("blob").addPathSegment(rev)
            for (part in parts) {
                file.addPathSegment(part)
                link.addPathSegment(part)
            }
            // Require the complete encoded content and verify it against Git's blob identity.
            val entry = JSONObject(fetch(file.addQueryParameter("ref",rev).build()).body)
            require(entry.optString("type") == "file" && entry.optString("encoding") == "base64" &&
                entry.getString("path") == path && !entry.has("submodule_git_url")) { "需要可完整读取的普通文件" }
            val encoded = entry.getString("content").replace("\n","").replace("\r","")
            val bytes = java.util.Base64.getDecoder().decode(encoded)
            require(bytes.size == entry.getInt("size") && bytes.size <= 512 * 1024) { "文件过大或内容不完整" }
            val blob = MessageDigest.getInstance("SHA-1")
            blob.update(("blob " + bytes.size + "\u0000").toByteArray(Charsets.US_ASCII))
            require(hex(blob.digest(bytes)) == entry.getString("sha")) { "上游文件内容与 Git 对象不符" }
            require(0.toByte() !in bytes) { "仅支持 UTF-8 文本文件" }
            val body = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            return render(link.build(),JSONObject().put("commit",rev).put("path",path).put("gitBlob",entry.getString("sha")),body,page)
        }

        val endpoint = root.newBuilder()
        when (kind) {
            "pull" -> {
                val number = integer(args,"number",0)
                require(number > 0) { "需要正整数 PR 编号" }
                endpoint.addPathSegment("pulls").addPathSegment(number.toString())
                link.addPathSegment("pull").addPathSegment(number.toString())
            }
            "commit" -> {
                val rev = args.getString("ref")
                require(sha.matches(rev)) { "提交需要完整的 40 位 SHA" }
                endpoint.addPathSegment("commits").addPathSegment(rev).addQueryParameter("per_page","1")
                link.addPathSegment("commit").addPathSegment(rev)
            }
            "release" -> {
                val tag = args.getString("tag")
                require(validRef(tag)) { "无效发布标签" }
                endpoint.addPathSegments("releases/tags").addPathSegment(tag)
                link.addPathSegments("releases/tag").addPathSegment(tag)
            }
        }
        val url = endpoint.build()
        val source = JSONObject(fetch(url).body)
        val facts = JSONObject().put("observedAt",Instant.now().toString())
        val keys = when (kind) {
            "repository" -> listOf("full_name","stargazers_count","forks_count","default_branch","created_at","pushed_at")
            "pull" -> listOf("number","title","state","merged_at","merge_commit_sha","created_at","updated_at")
            "release" -> listOf("name","tag_name","published_at","prerelease","draft")
            else -> listOf("sha")
        }
        for (key in keys) if (source.has(key)) facts.put(key,source.get(key))
        if (kind == "repository") return url.toString() + "\n" + facts
        val commit = if (kind == "commit") source.getJSONObject("commit") else null
        if (commit != null) facts.put("committedAt",commit.getJSONObject("committer").getString("date"))
        val author = source.optJSONObject("user") ?: source.optJSONObject("author")
        author?.optString("login")?.let { facts.put("author",it) }
        val body = commit?.getString("message") ?: if (source.isNull("body")) "" else source.getString("body")
        return render(link.build(),facts,body,page)
    }

    private fun integer(args: JSONObject, key: String, default: Int): Int {
        if (!args.has(key)) return default
        return args.get(key).toString().toIntOrNull() ?: error("需要整数参数 $key")
    }

    private fun listPage(root: HttpUrl, repoLink: HttpUrl, kind: String, page: Int): String {
        val url = root.newBuilder().addPathSegment(kind)
            .addQueryParameter("state", "all").addQueryParameter("sort", "created").addQueryParameter("direction", "asc")
            .addQueryParameter("per_page", "10").addQueryParameter("page", (page.toLong() + 1).toString()).build()
        val response = fetch(url)
        val records = JSONArray(response.body)
        val items = JSONArray()
        val seen = mutableSetOf<Int>()
        val isPull = kind == "pulls"
        for (index in 0 until records.length()) {
            val record = records.getJSONObject(index)
            if (!isPull && record.has("pull_request")) continue
            val number = integer(record, "number", 0)
            require(number > 0) { "上游记录缺少编号" }
            if (!seen.add(number)) continue
            val link = record.getString("html_url")
            val canonical = repoLink.newBuilder().addPathSegment(if (isPull) "pull" else "issues")
                .addPathSegment(number.toString()).build()
            require(link.equals(canonical.toString(), ignoreCase = true)) { "上游记录链接与仓库或编号不符" }
            val state = record.getString("state")
            val status = when {
                isPull && !record.isNull("merged_at") -> "merged"
                isPull && state == "open" && record.optBoolean("draft") -> "draft"
                else -> state
            }
            val item = JSONObject().put("number", number).put("kind", if (isPull) "pull" else "issue")
                .put("title", record.getString("title")).put("state", state).put("status", status).put("url", link)
                .put("author", record.optJSONObject("user")?.getString("login") ?: JSONObject.NULL)
            if (isPull) {
                for (key in listOf("merged_at", "draft")) if (record.has(key)) item.put(key, record.get(key))
            }
            items.put(item)
        }
        val result = JSONObject().put("observedAt", Instant.now().toString()).put("page", page)
            .put("nextPage", if (response.hasNext) page.toLong() + 1 else JSONObject.NULL).put("items", items)
        return url.toString() + "\n" + result
    }

    private fun validSegment(part: String) = part.isNotEmpty() && part != "." && part != ".." &&
        part.none { it == '\\' || it.isISOControl() }

    private fun validRef(ref: String) = ref.length in 1..256 && ref.split('/').all(::validSegment)

    private fun render(link: HttpUrl, facts: JSONObject, body: String, page: Int): String {
        val pages = TextPages(body)
        val bytes = body.toByteArray(Charsets.UTF_8)
        facts.put("bytes",bytes.size).put("sha256",hex(MessageDigest.getInstance("SHA-256").digest(bytes)))
            .put("page",page).put("pages",pages.count).put("text",pages.read(page))
        return link.toString() + "\n" + facts
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private data class SourcePage(val body: String, val hasNext: Boolean)

    private fun fetch(url: HttpUrl, accept: String = "application/vnd.github+json", limit: Int = 2 * 1024 * 1024): SourcePage {
        val request = Request.Builder().url(url).header("User-Agent","Reduction").header("Accept",accept).build()
        val call = http.newCall(request)
        return cancellation.onCancel(call::cancel).use {
            call.execute().use { response ->
                check(response.isSuccessful) { "GitHub HTTP ${response.code}" }
                val bytes = requireNotNull(response.body).byteStream().readNBytes(limit + 1)
                require(bytes.size <= limit) { "上游响应超出读取上限" }
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                val hasNext = response.headers("Link").any(nextLink::containsMatchIn)
                SourcePage(text, hasNext)
            }
        }
    }
}
