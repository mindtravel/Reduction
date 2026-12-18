package com.mindtravel.reduction.plugin.standard.cards.format

import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.Card
import org.apache.pdfbox.Loader
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.InputStream

/** Check the card formats a task declared at accept. Never follow links or run attached HTML. */
private const val SLIDES_GUIDE = "先在工作区写一个演示 HTML：其中必须有一行 const slides=[{\"draw\":\"node('封面',0,0)\"},...];（每页一个对象，draw 用 node('文字',x,y)、label('文字',x,y) 或 paragraph('文字',x,y) 标出可编辑文字）；文件末尾放 <script type=\"application/json\" id=\"card-pages\">{\"drawings\":[\"<svg><text data-slot='0'>封面</text></svg>\",...]}</script>，drawings 与 slides 页数相同，每页一个含图形或文字的 SVG，data-slot 是这页 draw 中可编辑文字从 0 开始的序号，至少一页有非空且不超过 1024 字的可编辑文字。用 card 建卡后，用 attach 传这个 HTML 在工作区的路径，工具会挂上原件并在正文末尾插入 <section data-card-attachment-block data-slides><a data-asset=\"a_附件ID\">文件名</a></section>；报告完成时把这张卡填进 deliverables。"

enum class CardDeliveryEvidence(val declared: String, val missing: String, val guide: String) {
    PAPER("paper", "缺少中英逐页对照卡。请附可打开的英文 PDF，并保存与原件页码对应的中文译文", ""),
    SLIDES("slides", "缺少卡内可播放编辑的演示。$SLIDES_GUIDE", SLIDES_GUIDE);

    fun acceptsHtml(html: String): Boolean = this == SLIDES && presentation(html)

    fun matches(card: Card, open: (AttachmentId) -> InputStream): Boolean {
        var remaining = 64 * 1024 * 1024
        fun original(link: Element): ByteArray {
            val key = link.attr("data-asset")
            val ref = card.attachments.single { "a_" + it.id.value == key }
            val bound = minOf(remaining,20 * 1024 * 1024)
            val bytes = open(ref.id).use { it.readNBytes(bound + 1) }
            remaining -= bytes.size
            require(bytes.size in 1..bound && BlobHash.of(bytes)==ref.content)
            return bytes
        }
        val doc = Jsoup.parse(card.document)
        val selector = if(this==PAPER) "section[data-pdf-group]" else "section[data-slides]"
        return doc.select(selector).any { group ->
            try {
                when(this) {
                    PAPER -> bilingual(group,::original)
                    SLIDES -> presentation(original(group.selectFirst("a[data-asset]")!!).decodeToString())
                }
            } catch (_: Exception) { false }
        }
    }

    companion object {
        fun of(declared: String): CardDeliveryEvidence? = entries.firstOrNull { it.declared == declared }
    }

    private fun bilingual(group: Element, original: (Element)->ByteArray): Boolean {
        val versions = group.children().filter { it.isTag("p","data-pdf-version") }
            .mapNotNull { it.children().firstOrNull { link -> link.isTag("a","data-asset") } }
        val english = versions.firstOrNull { it.text()=="英文原件" } ?: versions.first()
        fun pages(link: Element) = Loader.loadPDF(original(link)).use { pdf ->
            pdf.numberOfPages.also { require(it > 0 && pdf.pages.all { page -> page.hasContents() }) }
        }
        val count = pages(english)
        val paired = versions.firstOrNull { it.text()=="原页中英对照" }
        val chinese = versions.firstOrNull { it.text()=="原页中文" }
        if(paired!=null && chinese!=null) return paired!==english && pages(chinese)==count && pages(paired)==count
        val id = english.attr("data-asset").removePrefix("a_")
        val layout = group.children().single { it.tagName()=="details" && it.attr("data-pdf-translation")==id }
        val parts = layout.children().filter { it.isTag("a","data-asset") }
        if(parts.isEmpty()) {
            val rows = layout.children().filter { it.isTag("section","data-pdf-page") }
            return rows.size==count && rows.withIndex().all { (index,page) ->
                val blocks = page.children().filter { it.isTag("p","data-pdf-box") }
                page.attr("data-pdf-page").toInt()==index+1 && blocks.all {
                    validLayoutBlock(it.text(),JSONArray(it.attr("data-pdf-box")),JSONArray(it.attr("data-pdf-masks")),
                        it.attr("data-pdf-size").toDouble())
                }
            }
        }
        var next = 0
        for(link in parts) {
            val part = JSONObject(original(link).decodeToString())
            if(part.getInt("version")!=1 || part.getString("reference")!=id || part.getInt("start")!=next)return false
            for(row in part.getJSONArray("pages").items()) {
                if(row !is JSONArray || ++next>count)return false
                for(b in row.items()) if(b !is JSONObject || !validLayoutBlock(b.getString("text"),b.getJSONArray("box"),
                        b.getJSONArray("masks"),b.getDouble("size")))return false
            }
        }
        return next==count
    }

    private fun Element.isTag(tag:String, key:String) = tagName()==tag && hasAttr(key)

    private fun presentation(html: String): Boolean {
        val marker = """<script type="application/json" id="card-pages">"""
        val opened = html.lastIndexOf(marker)
        if (opened < 0) return false
        val closed = html.indexOf("</script>", opened + marker.length)
        if (closed < 0 || closed - opened > 2_000_000) return false
        val frames = html.substring(opened + marker.length, closed)
        val drawings = JSONObject(frames).getJSONArray("drawings")
        val header = Regex("""\bconst\s+slides\s*=\s*(?=\[)""").find(html) ?: return false
        val start = header.range.last + 1
        val end = html.indexOf('\n', start).takeIf { it >= 0 } ?: html.length
        val data = Regex("""^(\[.*])\s*;""").find(html.substring(start, end)) ?: return false
        val slides = JSONArray(data.groupValues[1])
        if (slides.length() < 1 || slides.length() != drawings.length()) return false
        val label = Regex("""\b(?:node|label|paragraph)\(\s*('(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*")""")
        var editable = false
        for (i in 0 until slides.length()) {
            val draw = slides.getJSONObject(i).getString("draw")
            val labels = label.findAll(draw).map { it.groupValues[1] }.toList()
            val raw = drawings.getString(i)
            if (!Regex("""^\s*<svg(?:\s|>)""", RegexOption.IGNORE_CASE).containsMatchIn(raw) ||
                !Regex("""</svg>\s*$""", RegexOption.IGNORE_CASE).containsMatchIn(raw) ||
                !Regex("""<(?:text|rect|path|image|circle|ellipse|polygon|polyline|line)(?:\s|>)""", RegexOption.IGNORE_CASE).containsMatchIn(raw))
                return false
            val svg = Jsoup.parse(raw, "", Parser.xmlParser()).children().single()
            if (svg.tagName() != "svg" || svg.select("text,rect,path,image,circle,ellipse,polygon,polyline,line").isEmpty()) return false
            for (node in svg.select("text[data-slot]")) {
                val slot = node.attr("data-slot").toIntOrNull() ?: return false
                if (slot !in labels.indices) return false
                val text = labelText(labels[slot]).trim()
                if (text.isNotEmpty() && text.length <= 1024) editable = true
            }
        }
        return editable
    }
}

private fun labelText(raw: String): String {
    return if (raw[0] == '"') JSONTokener(raw).nextValue() as String
    else raw.substring(1, raw.length - 1).replace("\\'", "'").replace("\\\\", "\\")
}

internal fun validLayoutBlock(text: String, box: JSONArray, masks: JSONArray, size: Double): Boolean {
    fun rect(a: JSONArray) = a.length()==4 && a.items().all { it is Number && kotlin.math.abs(it.toDouble())<3 } &&
        a.getDouble(2)>0 && a.getDouble(3)>0
    return text.isNotBlank() && size>0 && size<1 && rect(box) && masks.items().all { it is JSONArray && rect(it as JSONArray) }
}

/** Return the first declared format that no reported card satisfies. */
fun missingCardDelivery(declared: List<String>, ids: List<String>,
                        card: (String) -> Card?, open: (AttachmentId) -> InputStream): String? {
    val required = declared.map { requireNotNull(CardDeliveryEvidence.of(it)) { "未知的成品格式：$it" } }.toSet()
    return required.firstOrNull { format ->
        ids.none { id -> card(id)?.let { format.matches(it,open) } == true }
    }?.missing
}

/** Android's org.json arrays are not iterable; this reads the values in order on both runtimes. */
private fun JSONArray.items(): List<Any?> = (0 until length()).map { get(it) }
