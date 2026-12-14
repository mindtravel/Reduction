package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.Card
import org.apache.pdfbox.Loader
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.InputStream

/** Check the data the card readers consume. Never follow links or run attached HTML. */
enum class CardDeliveryEvidence(val missing: String) {
    PAPER("缺少中英逐页对照卡。请附可打开的英文 PDF，并保存与原件页码对应的中文译文"),
    SLIDES("缺少卡内可播放编辑的演示。请附带分页画面和可选文字的演示 HTML");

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
                page.attr("data-pdf-page").toInt()==index+1 && blocks.isNotEmpty() && blocks.all {
                    validBlock(it.text(),JSONArray(it.attr("data-pdf-box")),JSONArray(it.attr("data-pdf-masks")),
                        it.attr("data-pdf-size").toDouble())
                }
            }
        }
        var next = 0
        for(link in parts) {
            val part = JSONObject(original(link).decodeToString())
            if(part.getInt("version")!=1 || part.getString("reference")!=id || part.getInt("start")!=next)return false
            for(row in part.getJSONArray("pages")) {
                if(row !is JSONArray || row.isEmpty || ++next>count)return false
                for(b in row) if(b !is JSONObject || !validBlock(b.getString("text"),b.getJSONArray("box"),
                        b.getJSONArray("masks"),b.getDouble("size")))return false
            }
        }
        return next==count
    }

    private fun Element.isTag(tag:String, key:String) = tagName()==tag && hasAttr(key)

    private fun validBlock(text:String, box:JSONArray, masks:JSONArray, size:Double):Boolean {
        fun rect(a:JSONArray) = a.length()==4 && a.all { it is Number && kotlin.math.abs(it.toDouble())<3 } &&
            a.getDouble(2)>0 && a.getDouble(3)>0
        return text.isNotBlank() && size>0 && size<1 && rect(box) && masks.all { it is JSONArray && rect(it) }
    }

    private fun presentation(html: String): Boolean {
        val marker = """<script type="application/json" id="card-pages">"""
        val frames = html.substringAfterLast(marker,"").substringBefore("</script>","")
        if(frames.length !in 1..2_000_000)return false
        val drawings = JSONObject(frames).getJSONArray("drawings")
        val start = Regex("""\bconst\s+slides\s*=\s*(?=\[)""").find(html)?.range?.last ?: return false
        val end = html.indexOf('\n',start).takeIf { it>=0 } ?: html.length
        val data = Regex("""^(\[.*])\s*;""").find(html.substring(start+1,end)) ?: return false
        val slides = JSONArray(data.groupValues[1])
        if(slides.length()<2 || slides.length()!=drawings.length())return false
        val label = Regex("""\b(?:node|label|paragraph)\(\s*('(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*")""")
        var editable = false
        for(i in 0 until slides.length()) {
            val labels = label.findAll(slides.getJSONObject(i).getString("draw")).map { it.groupValues[1] }.toList()
            val svg = Jsoup.parse(drawings.getString(i),"",Parser.xmlParser()).children().single()
            if(svg.tagName()!="svg" || svg.select("text,rect,path,image,circle,ellipse,polygon,polyline,line").isEmpty())return false
            for(node in svg.select("text[data-slot]")) {
                val slot = node.attr("data-slot").toIntOrNull() ?: return false
                if(slot !in labels.indices)return false
                if(labels[slot].length>2) editable=true
            }
        }
        return editable
    }
}

/** Interpret only explicit format requests in human messages, never the worker's promise. */
private fun requestedCardFormats(text: String, attachedHtml: Boolean): Set<CardDeliveryEvidence> = buildSet {
    val ask = text.lowercase().replace(Regex("""\s+"""), "")
    if (Regex("只要文字|只写说明|仅讨论|只讨论|讨论如何|分析如何|只需分析").containsMatchIn(ask)) return@buildSet
    val card = "卡" in ask || "card" in ask
    if (("paperhelper" in ask || card && Regex("论文|arxiv|pdf|paper").containsMatchIn(ask)) &&
        Regex("(中英|英中|双语)(文)?(逐页|分页|对照|并排|左右|标注)|逐页(中英|双语)").containsMatchIn(ask) &&
        !Regex("不(需要|用|要)(中英|对照|双语)").containsMatchIn(ask))
        add(CardDeliveryEvidence.PAPER)
    if ((attachedHtml || Regex("演示|幻灯|ppt|html|动画|slides").containsMatchIn(ask)) &&
        Regex("卡片?(里|中|内|上)|在card|incard").containsMatchIn(ask) &&
        Regex("编辑|修改|改字|edit").containsMatchIn(ask) &&
        !Regex("不(需要|用|要).{0,8}(编辑|播放)|讨论如何|分析如何").containsMatchIn(ask))
        add(CardDeliveryEvidence.SLIDES)
}

/** Return the first unsatisfied requirement, leaving ordinary reports alone. */
fun missingCardDelivery(requests: List<Pair<String, Boolean>>, ids: List<String>,
                        card: (String) -> Card?, open: (AttachmentId) -> InputStream): String? {
    val required = requests.flatMap { (text, html) -> requestedCardFormats(text,html) }.toSet()
    return required.firstOrNull { format ->
        ids.none { id -> card(id)?.let { format.matches(it,open) } == true }
    }?.missing
}
