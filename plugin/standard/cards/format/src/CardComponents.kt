package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Range
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import com.mindtravel.reduction.plugin.standard.cards.format.privacy.CardPrivacy
import com.mindtravel.reduction.runtime.api.card.CARD_VERSION_CHANGED
import java.security.MessageDigest

/** Pure component operations on the authored CARD document. The host owns authorization and storage. */
object CardComponents {
    private const val emptyCard = "<!doctype html><html><head></head><body></body></html>"
    private val htmlDocument = Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE)
    private val indexToken = Regex("[0-9]+")

    fun revision(source: String): String = MessageDigest.getInstance("SHA-256")
        .digest(("card-components-v2\u0000" + CardComponentCapabilities.declarationSha256 + "\u0000" + source)
            .toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    /** Each directory block's markup, in order; a document that is not CARD HTML is one block. */
    fun blockMarkup(source: String): List<String> {
        if (source.isBlank()) return emptyList()
        if (!htmlDocument.containsMatchIn(source)) return listOf(source)
        return runCatching { blocks(parse(source)).map(Element::outerHtml) }.getOrDefault(listOf(source))
    }

    fun mediaFragment(id: String, mediaType: String, alt: String, caption: String? = null): String =
        compactCardComponent(cardMedia(id, mediaType, alt, caption)).outerHtml()

    fun apply(request: JSONObject): JSONObject {
        val source = request.cardString("source")
        require(source.isBlank() || htmlDocument.containsMatchIn(source)) { "需要经过导入转换的 CARD 文档" }
        val card = AuthoredCard(source,request.optString("cardId"))
        val change = request.optJSONObject("change")
        if (request.has("change") && !request.isNull("change")) requireNotNull(change) { "需要 CARD 组件对象" }
        return if (change == null) card.directory() else card.edit(change, request)
    }

    private class AuthoredCard(source: String, private val cardId:String) {
        private val markup = source.ifEmpty { emptyCard }
        private val doc = parse(markup)
        private val body = doc.body()
        private val items = blocks(doc)
        private val revision = revision(source)
        private val tables by lazy { CardTableEdits(items.filter { it.normalName() == "table" },revision,cardId) }

        init {
            CardPrivacy.validateHtml(markup)
            require(body.sourceRange().authored) { "HTML 卡片缺少 body" }
        }

        private val tableIndices by lazy { body.select("table").withIndex().associate { it.value to it.index } }

        fun directory(): JSONObject {
            val labels = items.map(::label)
            val counts = labels.groupingBy { it }.eachCount()
            val entries = items.mapIndexed { index, tag ->
                val title = labels[index]
                val result = JSONObject().put("tag", tag.normalName()).put("ref", "$revision.${index + 1}")
                    .put("private", tag.closest(CardComponentCapabilities.privacyContainers) != null)
                    .put("privacyContainer", CardPrivacyComponents.isContainer(tag))
                    .put("capabilities", CardComponentCapabilities.flags(tag))
                if (title.isNotEmpty() && title.codePointCount(0, title.length) <= 60 && counts[title] == 1) {
                    result.put("target", title)
                } else {
                    val limit = title.offsetByCodePoints(0, minOf(60, title.codePointCount(0, title.length)))
                    result.put("preview", title.substring(0, limit)).put("empty", emptyParagraph(tag))
                }
                if (tag.normalName() == "table") tables.describe(tag,result.put("sourceTableIndex",tableIndices.getValue(tag)))
                tag.selectFirst("[data-asset]")?.let { node ->
                    val asset = node.attr("data-asset")
                    result.put("asset", asset)
                    CardAssetIds.storeId(asset)?.let { result.put("storeId", it) }
                }
                if (tag.normalName() == "figure") {
                    tag.selectFirst("[data-asset]")?.let { result.put("media", CardAssetIds.storeId(it.attr("data-asset"))) }
                    tag.selectFirst("figcaption")?.let { result.put("caption", text(it)) }
                }
                result
            }
            return JSONObject().put("revision", revision).put("blocks", JSONArray(entries))
        }

        fun edit(change: JSONObject, request: JSONObject): JSONObject {
            if (change.optString("action") in setOf("table.cell.replace","table.cells.replace","table.merge","table.unmerge","table.range.describe")) {
                return tables.edit(markup,change).also { if(it.has("source")) CardPrivacy.validateHtml(it.getString("source")) }
            }
            if (change.has("private")) {
                require(change.keys().asSequence().toSet() == setOf("ref", "private")) {
                    "隐私操作需要当前组件 ref 和 private 布尔值"
                }
                val value = change.get("private") as? Boolean
                    ?: throw IllegalArgumentException("private 需要布尔值")
                val (number, selected) = resolve(change.cardString("ref"))
                return result(CardPrivacyComponents.setPrivate(markup, selected, value), number)
            }
            if (change.has("note")) {
                val region = if (change.has("ref")) {
                    val (_, tag) = resolve(change.cardString("ref"))
                    bounds(tag).let { it.start until it.end }
                } else markup.indices
                return JSONObject().put("source", CardComponentAnnotations.note(markup, body, region, change.cardString("note")))
            }
            val files = request.optJSONObject("files") ?: JSONObject()
            if (change.has("at")) return at(change, files)
            val named = change.has("row")
            val byTarget = change.has("target")
            val byRef = change.has("ref")
            val position = when {
                named -> namedCardCell(items, change)
                byRef -> resolve(change.cardString("ref"))
                byTarget -> {
                    val wanted = change.cardString("target").trim()
                    val matches = items.indices.filter { wanted.isNotEmpty() && label(items[it]) == wanted }
                    if (matches.isEmpty()) {
                        CardComponentAnnotations.replace(markup, body, change, wanted)?.let {
                            return JSONObject().put("source", it).put("revision", revision(it))
                        }
                    }
                    // The component list shows a ref beside each label; a ref handed in as the target means that component.
                    if (matches.isEmpty() && Regex("[0-9a-f]{8,}\\.\\d+").matches(wanted)) resolve(wanted)
                    else {
                        require(matches.size == 1) {
                            if (matches.isEmpty()) "目标不存在" else "目标匹配多个组件，请用组件目录的 ref 和 old"
                        }
                        val index = matches.single()
                        index + 1 to items[index]
                    }
                }
                change.has("block") -> {
                    require(request.optString("revision") == revision) { CARD_VERSION_CHANGED }
                    val number = change.get("block") as? Int
                    require(number != null && number in 1..items.size) { "组件编号不存在" }
                    number to items[number - 1]
                }
                else -> null
            }
            if (position == null) {
                val component = buildCardComponent(change, files)
                val at = bounds(body).closing
                val output = markup.replaceRange(at, at, component.outerHtml())
                return result(output, blocks(parse(output)).size)
            }
            val (number, selected) = position
            val block = items[number - 1]
            return update(block, selected, number, change)
        }

        private fun resolve(ref: String): Pair<Int, Element> {
            val token = ref.substringBefore('.')
            val index = ref.substringAfter('.', "")
            val number = index.takeIf(indexToken::matches)?.toIntOrNull()
            require(token == revision && number != null && number in 1..items.size) {
                "stale_ref：$CARD_VERSION_CHANGED"
            }
            return number to items[number - 1]
        }

        private fun at(change: JSONObject, files: JSONObject): JSONObject {
            val location = change.get("at")
            val side = (location as? JSONObject)?.keys()?.asSequence()?.toList()?.let { keys ->
                require(keys.size == 1 && keys.single() in setOf("before", "after")) {
                    "at 只接受一个 before 或 after，值为当前组件 ref"
                }
                keys.single()
            }
            val ref = if (location is JSONObject) location.cardString(requireNotNull(side)) else location as? String
            require(ref != null) { "at 需要当前组件 ref，例如 at:{after:ref}" }
            val (index, anchor) = resolve(ref)
            require(CardComponentCapabilities.supports(anchor, "insert") &&
                anchor.parents().none { it.`is`(CardComponentCapabilities.movementBlockedAncestors) }) {
                "请选择段落或其他独立组件作为位置"
            }
            val span = bounds(anchor)
            if (change.has("move")) return move(change.cardString("move"), side, anchor, span)
            val component = buildCardComponent(change, files)
            val (start, end) = when {
                side == "after" -> span.end to span.end
                side == "before" || !emptyParagraph(anchor) -> span.start to span.start
                else -> span.start to span.end
            }
            return result(markup.replaceRange(start, end, component.outerHtml()), index + if (side == "after") 1 else 0)
        }

        private fun move(ref: String, side: String?, anchor: Element, span: Bounds): JSONObject {
            val (index, source) = resolve(ref)
            require(side != null && source !== anchor && source.parent() === anchor.parent() &&
                CardComponentCapabilities.supports(source, "move") &&
                source.parents().none { it.`is`(CardComponentCapabilities.movementBlockedAncestors) }) {
                "移动需要同一容器内两个不同的独立组件及 before/after 方向"
            }
            val after = side == "after"
            val neighbor = if (after) anchor.nextElementSibling() else anchor.previousElementSibling()
            if (neighbor === source) return result(markup, index).put("status", "already_in_place")
            val from = bounds(source)
            val original = markup.substring(from.start, from.end)
            val insertion = if (after) span.end else span.start
            val offset = if (from.end <= insertion) insertion - (from.end - from.start) else insertion
            val output = markup.removeRange(from.start, from.end).replaceRange(offset, offset, original)
            if (after) anchor.after(source) else anchor.before(source)
            val expected = blocks(doc)
            require(blocks(parse(output)).map(Element::outerHtml) == expected.map(Element::outerHtml)) {
                "移动后组件顺序或内容校验失败"
            }
            return result(output, expected.indexOfFirst { it === source } + 1).put("status", "moved")
        }

        private fun update(block: Element, selected: Element, number: Int, change: JSONObject): JSONObject {
            CardComponentAnnotations.replaceSelected(markup, selected, change)?.let { return result(it, number) }
            val span = bounds(block)
            var target = selected
            if (change.has("cell")) {
                if (block.normalName() == "table") requireEditableCardTable(block)
                val cell = change.getJSONArray("cell")
                val row = cell.opt(0) as? Int
                val col = cell.opt(1) as? Int
                require(block.normalName() == "table" && cell.length() == 2 && row != null && col != null && row >= 1 && col >= 1) {
                    "cell 需要表体行列编号，从 1 开始"
                }
                target = bodyCardRows(block).getOrNull(row - 1)?.let(::cardCells)?.getOrNull(col - 1)
                    ?: throw IllegalArgumentException("单元格不存在")
            }
            if (change.has("text")) replaceText(target, change)
            if (change.has("view") || (change.has("row") || change.has("cell")) && block.hasAttr("data-chart")) {
                require(block.normalName() == "table") { "view 仅适用于表格" }
                setCardChart(block, if (change.has("view")) change.cardString("view") else block.attr("data-chart"))
            }
            require(change.has("text") || change.has("view")) { "请输入 text 或 view" }
            if (block.normalName() == "table") {
                // Both DOM parsers supply tbody for direct rows. Keep the authored tags on disk.
                block.children().filter { it.normalName() == "tbody" && !it.sourceRange().authored }.forEach { it.unwrap() }
            }
            return result(markup.replaceRange(span.start, span.end, block.outerHtml()), number)
        }
    }

    private fun replaceText(target: Element, change: JSONObject) {
        require(CardComponentCapabilities.supports(target, "text")) { "请定位到具体单元格或文字组件" }
        val value = change.cardString("text")
        if (change.has("old")) {
            val old = change.cardString("old")
            val matches = target.nodeStream().filter { it is TextNode }.map { it as TextNode }
                .filter { old.isNotEmpty() && it.wholeText.contains(old) }.toArray()
            val node = matches.singleOrNull() as? TextNode
            require(node != null && node.wholeText.indexOf(old) == node.wholeText.lastIndexOf(old)) {
                "原句未唯一匹配单个文字片段，请缩小选区"
            }
            node.text(node.wholeText.replaceFirst(old, value))
            return
        }
        var parent = target
        while (parent.childNodeSize() == 1 && parent.childNode(0) is Element) parent = parent.childNode(0) as Element
        require(parent === target && parent.childrenSize() == 0 ||
            parent !== target && parent.childNodeSize() == 1 && parent.childNode(0) is TextNode) {
            "混排段落请用 ref、old 和 text 修改其中一句"
        }
        parent.empty().appendText(value)
    }

    private fun emptyParagraph(tag: Element) =
        tag.normalName() == "p" && tag.childrenSize() == 0 && text(tag).isEmpty()

    private fun label(tag: Element): String = text(
        if (tag.normalName() == "table") tag.selectFirst("caption") ?: tag else tag
    )

    internal fun text(tag: Element, separator: String = " "): String = tag.nodeStream()
        .filter { it is TextNode }.map { (it as TextNode).wholeText.trim() }
        .filter { it.isNotEmpty() }.iterator().asSequence().joinToString(separator)

    private fun blocks(doc: Document): List<Element> = doc.body().select(CardComponentCapabilities.selector("directory")).filter { tag ->
        CardPrivacyComponents.isContainer(tag) || tag.parents().none { parent ->
            parent.`is`(CardComponentCapabilities.directoryBoundary)
        }
    }

    private fun parse(source: String): Document = Parser.htmlParser().setTrackPosition(true).parseInput(source, "").apply {
        outputSettings().prettyPrint(false)
    }

    private fun result(source: String, number: Int): JSONObject {
        CardPrivacy.validateHtml(source)
        return JSONObject().put("source", source).put("revision", revision(source)).put("block", number)
    }
}

internal val Range.authored: Boolean get() = isTracked && !isImplicit

internal data class Bounds(val start: Int, val opening: Int, val closing: Int, val end: Int)

internal fun bounds(element: Element): Bounds {
    val start = element.sourceRange()
    if (element.tag().isEmpty) {
        require(start.authored) { "组件缺少明确的源码位置" }
        return Bounds(start.startPos(), start.endPos(), start.endPos(), start.endPos())
    }
    val end = element.endSourceRange()
    require(start.authored && end.authored && start.endPos() <= end.startPos()) {
        "组件缺少明确的闭合标签，请使用精准补丁"
    }
    return Bounds(start.startPos(), start.endPos(), end.startPos(), end.endPos())
}

internal fun JSONObject.cardString(key: String): String =
    opt(key) as? String ?: throw IllegalArgumentException("需要文本字段：$key")
