package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/** Fetch complete public lists before opening a card transaction. Only the stamped region is mutable. */
class GitHubFeedbackCard private constructor(
    private val repo: String,
    private val section: String,
    val count: Int,
    val sources: List<ToolReceipt>
) {
    fun merge(original: String?): String {
        val part = BEGIN + "<!-- sha256:" + digest(section) + " -->" + section + END
        if (original == null) return "<!doctype html><html><body>" + part + "</body></html>"
        val start = original.indexOf(BEGIN)
        val end = original.indexOf(END)
        if (start < 0 && end < 0) {
            require(Jsoup.parse(original).select("section[data-github-repo]").isEmpty()) { "GitHub 自动区缺少边界，已保留原卡" }
            val bodyEnd = original.lastIndexOf("</body>", ignoreCase = true)
            if (bodyEnd >= 0) return original.replaceRange(bodyEnd, bodyEnd, part)
            require(!original.trimStart().startsWith("<")) { "卡片缺少正文结束标签，已保留原卡" }
            return original + "\n\n" + part
        }
        require(start >= 0 && end >= start + BEGIN.length && original.lastIndexOf(BEGIN) == start &&
            original.lastIndexOf(END) == end) { "GitHub 自动区边界不完整或重复，已保留原卡" }
        val previous = original.substring(start + BEGIN.length, end)
        val stamp = requireNotNull(STAMP.find(previous)) { "GitHub 自动区缺少校验值，已保留原卡" }
        val content = previous.substring(stamp.range.last + 1)
        require(digest(content) == stamp.groupValues[1]) { "GitHub 自动区内有手写修改，已保留原卡" }
        val oldSection = Jsoup.parseBodyFragment(content).body().children().singleOrNull()
        require(oldSection != null && oldSection.attr("data-github-repo").equals(repo, ignoreCase = true)) { "此自动区属于其他内容，已保留原卡" }
        return original.replaceRange(start, end + END.length, part)
    }

    companion object {
        private const val BEGIN = "<!-- reduction-github:begin -->"
        private const val END = "<!-- reduction-github:end -->"
        private val STAMP = Regex("^<!-- sha256:([0-9a-f]{64}) -->")
        private fun digest(text: String) = com.mindtravel.reduction.runtime.api.CanonicalJson.digest(text.toByteArray(Charsets.UTF_8))

        fun read(repo: String, query: (JSONObject) -> ToolExecution): GitHubFeedbackCard {
            val doc = Document.createShell("").apply { outputSettings().prettyPrint(false) }
            val section = doc.body().appendElement("section").attr("data-github-repo", repo)
            section.appendElement("h2").text("$repo · Issues 和 PR")
            val table = section.appendElement("table")
            val header = table.appendElement("thead").appendElement("tr")
            for (label in listOf("类型", "编号", "作者", "标题和原链接", "状态")) header.appendElement("th").text(label)
            val body = table.appendElement("tbody")
            val seen = mutableSetOf<Int>()
            val receipts = mutableListOf<ToolReceipt>()
            for (kind in listOf("issues", "pulls")) {
                var page = 0
                while (true) {
                    val response = query(JSONObject().put("repo", repo).put("resource", kind).put("page", page))
                    check(response.status == ToolExecution.Status.SUCCEEDED) { "未取得 GitHub 清单，已保留原卡" }
                    receipts.addAll(response.receipts)
                    val payload = JSONObject(response.text.substringAfter('\n'))
                    require(payload.getInt("page") == page)
                    val items = payload.getJSONArray("items")
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        val number = item.getInt("number")
                        if (!seen.add(number)) continue
                        val row = body.appendElement("tr")
                        row.appendElement("td").text(if (kind == "issues") "Issue" else "PR")
                        row.appendElement("td").text("#$number")
                        row.appendElement("td").text(if (item.isNull("author")) "作者未知" else item.getString("author"))
                        row.appendElement("td").appendElement("a").attr("href", item.getString("url")).text(item.getString("title"))
                        val status = when (val value = item.getString("status")) {
                            "open" -> "开放"
                            "closed" -> "已关闭"
                            "merged" -> "已合并"
                            "draft" -> "草稿"
                            else -> value
                        }
                        row.appendElement("td").text(status)
                    }
                    if (payload.isNull("nextPage")) break
                    require(payload.getInt("nextPage") == page + 1) { "GitHub 续页不连续，已保留原卡" }
                    page++
                }
            }
            if (seen.isEmpty()) {
                table.remove()
                section.appendElement("p").text("暂无 Issue 或 PR")
            }
            return GitHubFeedbackCard(repo, section.outerHtml(), seen.size, receipts)
        }
    }
}
