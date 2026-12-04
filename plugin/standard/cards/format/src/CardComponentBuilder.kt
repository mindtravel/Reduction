package com.mindtravel.reduction.plugin.standard.cards.format


import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.math.BigDecimal
import java.net.URI
import java.net.URL

private const val reductionRepository = "https://github.com/mindtravel/Reduction"
private val windowsPath = Regex("""^[A-Za-z]:[\\/].*""")
private val chartNumber = Regex("""(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.[0-9]+)?""")

private fun Char.isChartWhitespace(): Boolean =
    this in '\u0009'..'\u000D' || this in '\u2000'..'\u200A' || this in " \u00A0\u1680\u2028\u2029\u202F\u205F\u3000\uFEFF"

internal fun buildCardComponent(change: JSONObject, files: JSONObject): Element = when (change.cardString("type")) {
    "private" -> CardPrivacyComponents.build(change, files)
    "svg" -> Element("figure").appendChild(cardSvg(change.cardString("svg")))
    "text" -> buildText(change)
    "quote" -> buildQuote(change)
    "timeline" -> buildTimeline(change)
    "table" -> buildTable(change)
    "link" -> buildLink(change)
    "media" -> buildMedia(change, files)
    "attachment" -> CardAttachmentComponent(change.getJSONObject("attachment")).block()
    else -> throw IllegalArgumentException("未知组件类型")
}.let(::compactCardComponent)

internal fun compactCardComponent(element: Element): Element {
    val document = org.jsoup.nodes.Document("")
    document.outputSettings().prettyPrint(false)
    document.appendChild(element)
    return element
}

private fun element(name: String, text: String): Element = Element(name).appendText(text)

val cardTextStyles: List<String> = listOf("p", "h1", "h2", "h3", "blockquote", "routine")

private fun buildText(change: JSONObject): Element {
    val name = change.cardStringOr("style", "p")
    val text = change.cardString("text")
    require(name in cardTextStyles) { "不支持的文字样式" }
    if (name == "routine") {
        val aside = Element("aside").attr("data-card-routine", "")
        text.split(reductionRepository).forEachIndexed { index, part ->
            if (index > 0) aside.appendChild(element("a", reductionRepository).attr("href", reductionRepository))
            aside.appendText(part)
        }
        return aside
    }
    return element(name, text)
}

private fun buildQuote(change: JSONObject): Element {
    val text = change.cardString("quote")
    val url = change.cardString("source")
    val uri = runCatching { URI(url) }.getOrNull()
    val host = if (uri?.scheme.equals("https", true)) {
        uri?.host ?: runCatching { URL(url).host }.getOrNull()
    } else null
    require(text.isNotBlank() && !host.isNullOrBlank() && url.none(Char::isWhitespace)) {
        "引文需要非空原文和完整的 HTTPS 来源链接"
    }
    return Element("blockquote").attr("cite", url)
        .appendChild(element("p", text))
        .appendChild(Element("footer").appendChild(element("a", host.lowercase(java.util.Locale.ROOT)).attr("href", url)))
}

private fun buildTimeline(change: JSONObject): Element {
    val entries = change.optJSONArray("timeline")
    require(entries != null && entries.length() > 0) { "时间轴至少需要一个事件" }
    val timeline = Element("ol").attr("data-timeline", "")
    for (index in 0 until entries.length()) {
        val pair = entries.optJSONArray(index)
        val time = pair?.opt(0) as? String
        val description = pair?.opt(1) as? String
        require(pair?.length() == 2 && !time.isNullOrBlank() && !description.isNullOrBlank()) { "每项需要非空的时间和事件文字" }
        timeline.appendChild(Element("li").appendChild(element("strong", time))
            .appendText(" · ").appendChild(element("span", description)))
    }
    return timeline
}

private fun buildTable(change: JSONObject): Element {
    val rows = change.optJSONArray("rows")
    val width = rows?.optJSONArray(0)?.length() ?: 0
    require(rows != null && width > 0) { "rows 需要非空二维数组" }
    val table = Element("table")
    if (change.has("caption")) table.appendChild(element("caption", change.cardString("caption")))
    if (change.has("columns")) table.appendChild(Element("thead").appendChild(tableRow(change.optJSONArray("columns"), width, "th")))
    val body = table.appendElement("tbody")
    for (index in 0 until rows.length()) body.appendChild(tableRow(rows.optJSONArray(index), width, "td"))
    setCardChart(table, change.cardStringOr("view", "table"))
    CardTableEdits.identifyNew(table)
    return table
}

private fun tableRow(cells: JSONArray?, width: Int, name: String): Element {
    require(cells != null && cells.length() == width) { "表格各行列数应一致" }
    val row = Element("tr")
    for (index in 0 until cells.length()) {
        val text = when (val value = cells.get(index)) {
            is String -> value
            is Int, is Long -> value.toString()
            is Number -> {
                val number = value.toDouble()
                require(number.isFinite()) { "单元格需要文字或数字" }
                BigDecimal.valueOf(number).stripTrailingZeros().toPlainString()
            }
            else -> throw IllegalArgumentException("单元格需要文字或数字")
        }
        row.appendChild(element(name, text))
    }
    return row
}

private fun buildLink(change: JSONObject): Element {
    val url = change.cardString("url")
    val attr = when {
        url.substringBefore(':', "").equals("https", true) -> "href"
        url.startsWith('/') && !url.startsWith("//") || windowsPath.matches(url) -> "data-path"
        else -> throw IllegalArgumentException("链接需要 https 或绝对路径")
    }
    return element("a", change.cardString("text")).attr(attr, url)
}

private fun buildMedia(change: JSONObject, files: JSONObject): Element {
    val id = change.cardString("id")
    val caption = if (change.has("caption")) change.cardString("caption") else null
    return cardMedia(id, files.optString(id), caption.orEmpty(), caption)
}

internal fun cardMedia(id: String, mediaType: String, alt: String, caption: String?): Element {
    val mime = mediaType.substringBefore('/')
    require(mime in setOf("image", "audio", "video")) { "需要已挂载的图片、音频或视频 ID" }
    val media = Element(if (mime == "image") "img" else mime)
        .attr("data-asset", CardAssetIds.forStore(id)).attr("data-attachment", "media:$id")
    if (mime == "image") media.attr("alt", alt) else media.attr("controls", "")
    val figure = Element("figure").appendChild(media)
    if (caption != null) figure.appendChild(element("figcaption", caption))
    return figure
}

internal fun setCardChart(table: Element, view: String) {
    if (view == "table") {
        table.removeAttr("data-chart")
        return
    }
    require(view == "share" || view == "bar") { "view 可选 table、share、bar" }
    val invalid = "图表需要两列：标签和非负数值，且至少一个数值大于零"
    var total = 0.0
    for (row in bodyCardRows(table)) {
        val cells = cardCells(row)
        require(cells.size == 2) { invalid }
        // Match browser textContent. An inline element or br contributes no separator.
        val text = cells[1].nodeStream().iterator().asSequence().filterIsInstance<TextNode>()
            .joinToString("") { it.wholeText }.trim(Char::isChartWhitespace)
        require(chartNumber.matches(text)) { invalid }
        val number = text.replace(",", "").toDoubleOrNull()
        require(number != null && number.isFinite()) { invalid }
        total += number
    }
    require(total > 0.0 && total.isFinite()) { invalid }
    table.attr("data-chart", view)
}

internal fun bodyCardRows(table: Element): List<Element> = table.children()
    .filter { it.normalName() == "tbody" }
    .flatMap { group -> group.children().filter { it.normalName() == "tr" } }

internal fun cardCells(row: Element): List<Element> =
    row.children().filter { it.normalName() == "th" || it.normalName() == "td" }

internal fun namedCardCell(items: List<Element>, change: JSONObject): Pair<Int, Element> {
    require(change.has("text") && change.keys().asSequence().all { it in setOf("table", "row", "column", "text") }) {
        "按名称改单元格需要 row 和 text，可选 table、column"
    }
    val label = change.cardString("row").trim()
    require(label.isNotEmpty()) { "行名为空" }
    val caption = if (change.has("table")) change.cardString("table") else null
    val column = if (change.has("column")) change.cardString("column") else null
    val matches = mutableListOf<Pair<Int, Element>>()
    for ((index, table) in items.withIndex()) {
        if (table.normalName() != "table") continue
        if (caption != null && table.children().find { it.normalName() == "caption" }
                ?.let { CardComponents.text(it, "") } != caption) continue
        for (row in bodyCardRows(table)) {
            val cells = cardCells(row)
            val first = cells.firstOrNull() ?: continue
            if (CardComponents.text(first, "") != label) continue
            requireEditableCardTable(table)
            val col = if (column == null) {
                require(cells.size == 2) { "请指定列名" }
                1
            } else {
                val headers = table.children().filter { it.normalName() == "thead" }
                    .flatMap { it.children().filter { row -> row.normalName() == "tr" } }
                require(headers.size == 1) { "缺少唯一表头" }
                val columns = cardCells(headers.single()).mapIndexedNotNull { number, header ->
                    number.takeIf { CardComponents.text(header, "") == column }
                }
                columns.singleOrNull() ?: continue
            }
            cells.getOrNull(col)?.let { matches += (index + 1) to it }
        }
    }
    require(matches.size == 1) { "找不到唯一目标，请核对表名、行名和列名" }
    return matches.single()
}

private fun JSONObject.cardStringOr(key: String, default: String): String = if (has(key)) cardString(key) else default
