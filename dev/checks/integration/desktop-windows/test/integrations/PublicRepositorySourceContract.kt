package com.mindtravel.reduction.checks.desktopwindows.integrations

import com.mindtravel.reduction.plugin.tool.search.github.PublicRepositoryTool

import com.mindtravel.reduction.runtime.api.CancelSignal
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

internal fun verifyPublicRepositorySources() {
    val revision = "a".repeat(40)
    val path = "skills/updates/SKILL.md"
    val original = "x".repeat(3999) + "🌠\n第二页\n"
    val bytes = original.toByteArray(Charsets.UTF_8)
    val git = MessageDigest.getInstance("SHA-1")
    git.update(("blob " + bytes.size + "\u0000").toByteArray())
    val entry = JSONObject().put("type","file").put("path",path).put("encoding","base64")
        .put("sha",git.digest(bytes).joinToString("") { "%02x".format(it) })
        .put("size",bytes.size).put("content",Base64.getEncoder().encodeToString(bytes))
    val calls = mutableListOf<String>()
    fun row(number: Int, pull: Boolean = false): JSONObject = JSONObject()
        .put("number", number).put("title", "反馈 #$number")
        .put("state", "closed").put("user", JSONObject().put("login", "upstream"))
        .put("html_url", "https://github.com/Example/Project/" + (if (pull) "pull/" else "issues/") + number)
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.method == "GET" && request.url.host == "api.github.com" && request.header("Authorization") == null)
        val prefix = "/repos/example/project"
        calls += request.url.encodedPath
        var next: String? = null
        val response = when (request.url.encodedPath) {
            "$prefix/issues", "$prefix/pulls" -> {
                check(request.url.queryParameter("state") == "all" && request.url.queryParameter("sort") == "created")
                check(request.url.queryParameter("direction") == "asc" && request.url.queryParameter("per_page") == "10")
                val list = JSONArray()
                when (request.url.encodedPath.substringAfterLast('/') to request.url.queryParameter("page")) {
                    "issues" to "1" -> {
                        for (n in 1..10) list.put(row(n, true).put("pull_request", JSONObject()))
                        next = "<https://api.github.com$prefix/issues?page=2>; rel=\"next\", <https://api.github.com$prefix/issues?page=3>; rel=\"last\""
                    }
                    "issues" to "2" -> {
                        list.put(row(11)).put(row(11)).put(row(12, true).put("pull_request", JSONObject()))
                            .put(row(13).put("user", JSONObject.NULL))
                    }
                    "issues" to "3" -> Unit
                    "issues" to "4" -> list.put(row(14).put("html_url", "https://example.org/issue/14"))
                    "pulls" to "1" -> list
                        .put(row(12, true).put("merged_at", "2026-11-15T12:00:00Z").put("draft", false))
                        .put(row(14, true).put("state", "open").put("draft", true))
                        .put(row(15, true).put("merged_at", JSONObject.NULL).put("draft", true))
                    else -> error("Unexpected list page " + request.url)
                }
                list.toString()
            }
            "$prefix/commits/main" -> {
                check(request.header("Accept") == "application/vnd.github.sha")
                revision
            }
            "$prefix/contents/$path" -> {
                check(request.url.queryParameter("ref") == revision)
                entry.toString()
            }
            "$prefix/readme" -> "old readme"
            "/search/repositories" -> """{"items":[{"html_url":"https://github.com/example/project","description":"fixture"}]}"""
            prefix -> """{"full_name":"example/project","stargazers_count":31479,"forks_count":1522}"""
            "$prefix/pulls/1086" -> """{"number":1086,"title":"prototype","user":{"login":"dev"},"body":"10 rounds, 5064 to 1489 ms","merged_at":"2026-11-12T07:19:17Z"}"""
            "$prefix/releases/tags/v1.0.0" -> """{"tag_name":"v1.0.0","published_at":"2026-10-30T03:44:20Z","body":"first release"}"""
            "$prefix/commits/$revision" -> """{"sha":"$revision","commit":{"message":"measurements","committer":{"date":"2026-11-12T05:57:25Z"}}}"""
            else -> error("Unexpected request " + request.url)
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .apply { next?.let { header("Link", it) } }
            .body(response.toResponseBody()).build()
    }.build()
    val tool = PublicRepositoryTool(CancelSignal(),http)
    val args = JSONObject().put("repo","example/project")
    check(tool.execute(args.toString()) == "https://github.com/example/project#readme\nold readme")
    check(tool.executeWithOutcome("""{"query":"fixture","repo":null}""").receipts.single().kind == "search")

    fun read(resource: String, extra: JSONObject = JSONObject()): JSONObject {
        val a = JSONObject(args.toString()).put("resource",resource)
        for (k in extra.keySet()) a.put(k, extra.get(k))
        val result = tool.executeWithOutcome(a.toString())
        val receipt = result.receipts.single()
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(result.text.toByteArray())
            .joinToString("") { "%02x".format(it) }
        check(receipt.kind == "source" && receipt.ref == result.text.substringBefore('\n') && receipt.revision == expectedHash)
        return JSONObject(result.text.substringAfter('\n'))
    }
    val file = JSONObject().put("path",path).put("ref","main")
    val first = read("file",file)
    check(first.getString("commit") == revision && first.getInt("pages") == 2 && first.getInt("bytes") == bytes.size)
    val count = calls.size
    check(runCatching { read("file",file.put("page",1)) }.isFailure && calls.size == count)
    val second = read("file",file.put("ref",revision))
    check(first.getString("text") + second.getString("text") == original)
    check(second.getString("sha256") == first.getString("sha256"))
    check(read("repository").getInt("stargazers_count") == 31479)
    val filtered = read("issues")
    check(filtered.getJSONArray("items").length() == 0 && filtered.getInt("nextPage") == 1)
    val last = read("issues", JSONObject().put("page", filtered.getInt("nextPage")))
    val issues = last.getJSONArray("items")
    check(last.isNull("nextPage") && !last.isNull("observedAt") && issues.length() == 2)
    val issue = issues.getJSONObject(0)
    check(issue.getInt("number") == 11 && issue.getString("author") == "upstream" && issue.getString("kind") == "issue")
    check(issue.getString("state") == "closed" && issue.getString("title") == "反馈 #11" &&
        issue.getString("url") == "https://github.com/Example/Project/issues/11")
    check(issues.getJSONObject(1).getInt("number") == 13 && issues.getJSONObject(1).has("author") && issues.getJSONObject(1).isNull("author"))
    check(read("issues", JSONObject().put("page", 2)).getJSONArray("items").length() == 0)
    check(runCatching { read("issues", JSONObject().put("page", 3)) }.isFailure)
    val pullList = read("pulls")
    val pull = pullList.getJSONArray("items").getJSONObject(0)
    check(pullList.isNull("nextPage") && pull.getInt("number") == 12 && pull.getString("kind") == "pull" &&
        pull.getString("author") == "upstream" && pull.getString("url") == "https://github.com/Example/Project/pull/12")
    check(pull.getString("merged_at") == "2026-11-15T12:00:00Z" && !pull.getBoolean("draft"))
    check(pull.getString("state") == "closed" && pull.getString("status") == "merged")
    check(pullList.getJSONArray("items").getJSONObject(1).getString("status") == "draft")
    check(pullList.getJSONArray("items").getJSONObject(2).getString("status") == "closed")
    val beforeRejected = calls.size
    check(runCatching { read("pulls", JSONObject().put("number", 12)) }.isFailure &&
        runCatching { read("issues", JSONObject().put("page", -1)) }.isFailure && calls.size == beforeRejected)
    check(read("pull",JSONObject().put("number",1086)).getString("author") == "dev")
    check(read("release",JSONObject().put("tag","v1.0.0")).getString("published_at") == "2026-10-30T03:44:20Z")
    check(read("commit",JSONObject().put("ref",revision)).getString("text") == "measurements")
    entry.put("sha","0".repeat(40))
    check(runCatching { read("file",file) }.isFailure)
}
