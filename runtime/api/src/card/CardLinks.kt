package com.mindtravel.reduction.runtime.api.card

import org.json.JSONArray
import org.json.JSONObject

/** Host-issued card addresses and their escaped Markdown link text. */
object CardLinks {
    data class Link(val title: String, val href: String)
    data class Undo(val title: String, val href: String, val beforeRevision: String)
    data class Reply(val cards: List<Link> = emptyList(), val undos: List<Undo> = emptyList())

    fun href(id: String) = "#card=" + java.net.URLEncoder.encode(id,"UTF-8").replace("+","%20")

    fun link(id: String, title: String) = Link(title, href(id))

    /** Keep the first occurrence of each card target. */
    fun distinct(links: Iterable<Link>): List<Link> = links.distinctBy { it.href }

    fun undo(id: String, title: String, beforeRevision: String) = Undo(title, href(id), beforeRevision)

    /** Undoes every card change of one batch, such as one message's quick edits. */
    const val BATCH = "#card-batch="
    fun batchUndo(batchId: String) = Undo("已改", BATCH + batchId, batchId)
    fun batchOf(undo: Undo): String? = undo.href.removePrefix(BATCH).takeIf { undo.href.startsWith(BATCH) && it == undo.beforeRevision && it.isNotEmpty() }

    /** One entry per card in a reply, identified by the version the card had before that reply. */
    fun distinctUndos(undos: Iterable<Undo>): List<Undo> = undos.distinctBy { it.href }

    fun undosJson(undos: List<Undo>): JSONArray = JSONArray(undos.map { undo ->
        JSONObject().put("title", undo.title).put("href", undo.href).put("beforeRevision", undo.beforeRevision)
    })

    fun undosFromJson(rows: JSONArray?): List<Undo> {
        if (rows == null) return emptyList()
        val result = ArrayList<Undo>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val href = row.optString("href")
            val beforeRevision = row.optString("beforeRevision")
            if (!(href.startsWith("#card=") && href.length > 6 || href.startsWith(BATCH)) || beforeRevision.isBlank()) continue
            result += Undo(row.optString("title"), href, beforeRevision)
        }
        return distinctUndos(result)
    }

    fun merge(first: Reply, second: Reply) = Reply(
        distinct(first.cards + second.cards),
        distinctUndos(first.undos + second.undos)
    )

    fun linksJson(links: List<Link>): JSONArray = JSONArray(links.map { link ->
        JSONObject().put("title", link.title).put("href", link.href)
    })

    fun linksFromJson(rows: JSONArray?): List<Link> {
        if (rows == null) return emptyList()
        val result = ArrayList<Link>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val href = row.optString("href")
            if (!href.startsWith("#card=") || href.length <= 6) continue
            result += Link(row.optString("title"), href)
        }
        return distinct(result)
    }

    private val punctuation = Regex("""[\\\[\]*_~\x60<>&!]""")

    fun label(title: String, href: String?): String {
        val label = punctuation.replace(title) { "\\" + it.value }
        return if (href != null && href.startsWith("#card=") && href.length > 6 &&
            href.none { it.isWhitespace() || it == '(' || it == ')' }) "[$label]($href)" else label
    }
}
