package com.mindtravel.reduction.desktop

import java.io.File
import java.util.Base64
import org.json.JSONObject

internal object TicketPaperArtifacts {
    fun list(ticket: JSONObject): List<JSONObject> {
        require(!ticket.has("pdfSha256") && !(ticket.has("arxivId") && ticket.has("card"))) {
            "工单含旧论文回执，须先离线核验转换；原始证据未修改"
        }
        if (!ticket.has("papers")) return emptyList()
        val papers = ticket.getJSONArray("papers")
        val rows = (0 until papers.length()).map(papers::getJSONObject)
        require(rows.map { it.getString("arxivId") }.distinct().size == rows.size) { "论文回执编号重复" }
        for (row in rows) {
            val identifier = row.getString("arxivId")
            require(ArxivPaper.identify(identifier) == identifier && Regex("v[1-9][0-9]*$").containsMatchIn(identifier)) {
                "论文回执必须使用固定版本编号"
            }
            require(row.getString("pdfSha256").matches(Regex("[0-9a-f]{64}"))) { "论文回执校验值无效" }
            if (row.has("card")) require(row.getString("card").isNotBlank()) { "已入卡回执缺少卡名" }
        }
        return rows
    }

    fun folder(base: File, ticket: JSONObject, identifier: String): File {
        if (ticket.optString("arxivId") == identifier) return base
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ArxivPaper.identify(identifier).toByteArray())
        return File(File(base, "papers"), key)
    }
}
