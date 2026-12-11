package com.mindtravel.reduction.plugin.tool.github

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults



import com.mindtravel.reduction.runtime.loading.tool.MaintainedCards

import com.mindtravel.reduction.runtime.api.model.JsonType

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Public repository metadata for the assistant. */
class GitHubTool(private val cards: MaintainedCards, private val writes: GitHubWrites? = null) : ChatTool {
    override val metadata = CapabilityMetadata(resources = setOf(CapabilityResource.NETWORK))
    override val spec = ToolSpec("github", ModelText.text("tool/github/description"),listOf(
        ToolParam("kind",ModelText.text("tool/github/param/kind"),choices=listOf("issues","pulls","releases","sync","create_issue","update_issue","comment","publish_card")),
        ToolParam("repo",ModelText.text("tool/github/param/repo"),false),
        ToolParam("number",ModelText.text("tool/github/param/number"),false,jsonType = JsonType.Integer),
        ToolParam("title",ModelText.text("tool/github/param/title"),false), ToolParam("body",ModelText.text("tool/github/param/body"),false),
        ToolParam("state",ModelText.text("tool/github/param/state"),false,choices=listOf("open","closed")),
        ToolParam("card",ModelText.text("tool/github/param/card"),false), ToolParam("path",ModelText.text("tool/github/param/path"),false),
        ToolParam("preview",ModelText.text("tool/github/param/preview"),false,jsonType = JsonType.Boolean),
        ToolParam("page",ModelText.text("tool/github/param/page"),false,jsonType = JsonType.Integer)
    ))
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()
    override fun execute(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        val repo = args.optString("repo","mindtravel/Reduction")
        require(Regex("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+").matches(repo) && repo.substringAfter('/') !in listOf(".","..")) { "需要 owner/repo" }
        val kind = args.getString("kind")
        if (kind in setOf("create_issue","update_issue","comment","publish_card")) return requireNotNull(writes).execute(repo,kind,args)
        if (kind == "sync") return sync(repo)
        require(kind in setOf("issues","pulls","releases"))
        val page = args.optInt("page",1)
        require(page > 0)
        val url = DesktopDefaults.localApi("github") + "/repos/$repo/$kind?per_page=20&page=$page" + if(kind=="releases") "" else "&state=all"
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(8))
            .header("User-Agent","Reduction").build()
        val response = http.send(request,HttpResponse.BodyHandlers.ofString())
        check(response.statusCode()==200) { "GitHub HTTP " + response.statusCode() }
        val raw = response.body()
        val records = JSONArray(raw)
        val items = JSONArray()
        for (i in 0 until records.length()) {
            val obj = records.getJSONObject(i)
            if (kind=="issues" && obj.has("pull_request")) continue
            val item = JSONObject()
            for (key in listOf("number","title","name","tag_name","state","html_url","updated_at","published_at","body"))
                if(obj.has(key)) item.put(key,obj.get(key))
            items.put(item)
        }
        return JSONObject().put("items",items).put("page",page).put("mayHaveNext",records.length()==20).toString()
    }

    private fun sync(repo: String): String {
        val name = if (repo.equals("mindtravel/Reduction", true)) "Reduction/GitHub/仓库动态" else "GitHub/$repo/仓库动态"
        val target = cards.open(name)
        val old = target.content
        val doc = org.jsoup.nodes.Document.createShell("")
        doc.outputSettings().prettyPrint(false)
        val section = doc.body().appendElement("section").attr("data-github-repo", repo)
        var count = 0
        for ((kind,title) in listOf("issues" to "Issues","pulls" to "Pull requests","releases" to "Releases")) {
            section.appendElement("h2").text(title)
            val list = section.appendElement("ul")
            var page = 1
            do {
                val result = JSONObject(execute(JSONObject().put("repo",repo).put("kind",kind).put("page",page++).toString()))
                val entries = result.getJSONArray("items")
                for (index in 0 until entries.length()) {
                    val record = entries.getJSONObject(index)
                    val li = list.appendElement("li")
                    val prefix = if (record.has("number")) "#"+record.getInt("number")+" " else ""
                    li.appendElement("a").attr("href",record.getString("html_url"))
                        .text(prefix + record.optString("title",record.optString("tag_name")))
                    li.appendText(" " + record.optString("state"))
                    count++
                }
            } while (result.getBoolean("mayHaveNext"))
            if (list.childrenSize()==0) list.replaceWith(org.jsoup.nodes.Element("p").text("暂无记录"))
        }
        val begin = "<!-- reduction-github:begin -->"
        val end = "<!-- reduction-github:end -->"
        fun digest(text: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val content = section.outerHtml()
        val part = begin + "<!-- sha256:" + digest(content) + " -->" + content + end
        val output = when {
            old == null -> "<!doctype html><html><body><h1>仓库动态</h1>$part</body></html>"
            old.indexOf(begin)>=0 && old.indexOf(end)>old.indexOf(begin) ->
                {
                    require(old.indexOf(begin)==old.lastIndexOf(begin) && old.indexOf(end)==old.lastIndexOf(end)) { "自动区标记重复，已保留原卡" }
                    val previous = old.substringAfter(begin).substringBefore(end)
                    val stamp = Regex("^<!-- sha256:([0-9a-f]{64}) -->").find(previous)
                    val intact = if (stamp == null) previous == content else
                        digest(previous.substring(stamp.range.last + 1)) == stamp.groupValues[1]
                    require(intact) { "自动区内有手写修改，已保留原卡；请将备注移到自动区外再刷新" }
                    old.replaceRange(old.indexOf(begin),old.indexOf(end)+end.length,part)
                }
            else -> {
                val at = old.lastIndexOf("</body>",ignoreCase=true)
                require(at >= 0) { "卡片缺少正文结束标签" }
                old.replaceRange(at,at,part)
            }
        }
        if (output != old) check(target.save(output)) { "卡片正在修改或已锁定，请稍后刷新" }
        return "已核对 $count 条记录：$name"
    }
}
