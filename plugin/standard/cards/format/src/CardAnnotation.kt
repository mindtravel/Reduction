package com.mindtravel.reduction.plugin.standard.cards.format

import org.jsoup.parser.Parser
import org.jsoup.nodes.TextNode
import org.json.JSONObject

/** Patch the original source range so unrelated markup and attachments keep their exact bytes. */
object CardAnnotation {
    fun comment(source: String, op: JSONObject): String {
        require(op.keys().asSequence().all { it in setOf("comment","quote") })
        val text = op.getString("comment").trim()
        val quote = if (op.has("quote")) op.getString("quote").trim().also { require(it.isNotEmpty()) } else null
        require(text.isNotEmpty()) { "请填写批注内容" }
        val body = Parser.htmlParser().setTrackPosition(true).parseInput(source,"").body()
        val note = org.jsoup.nodes.Element(if (quote == null) "aside" else "span").attr("data-card-comment","")
        note.appendElement("strong").text("〔批注〕")
        note.appendText(text)
        val anchor = if (quote == null) body else {
            val blocks = body.select("p,li,td,th,h1,h2,h3,h4,h5,h6,blockquote,figcaption,pre").filter { block ->
                if (block.closest("[data-card-comment]," + CardComponentCapabilities.privacyContainers + ",blockquote[data-pdf-note]") != null) return@filter false
                val visible = block.clone()
                visible.select("[data-card-comment]," + CardComponentCapabilities.privacyContainers).remove()
                visible.text().contains(quote)
            }
            blocks.filter { block -> blocks.none { child -> block !== child && child.parents().contains(block) } }
                .singleOrNull() ?: error("请选择能唯一定位段落的原文")
        }
        if (anchor.children().any { it.hasAttr("data-card-comment") && it.text() == note.text() }) return source
        val end = anchor.endSourceRange()
        val at = if (end.isTracked) end.start().pos() else {
            require(anchor === body) { "无法定位原文位置" }
            source.length
        }
        val markup = note.outerHtml()
        return source.replaceRange(at,at,markup)
    }

    fun pdfComment(source:String, reference:String, page:Int, label:String, text:String, quote:String):String {
        require(page > 0 && text.isNotBlank())
        val body = Parser.htmlParser().setTrackPosition(true).parseInput(source,"").body()
        val assetId = CardAssetIds.forStore(reference.removePrefix("media:"))
        val groups = body.select("section[data-pdf-group]").filter { group ->
            group.select("p[data-pdf-version] > a[data-asset]").any { it.attr("data-asset") == assetId }
        }
        require(groups.size <= 1) { "同一版本出现在多个 PDF 组中" }
        val group = groups.singleOrNull()
        if (group?.children()?.any { el -> el.hasAttr("data-pdf-note") &&
                el.selectFirst("a[data-asset]")?.let { it.attr("data-asset") == assetId && it.attr("data-page") == page.toString() } == true &&
                el.selectFirst("q")?.wholeText().orEmpty() == quote && el.selectFirst("p")?.wholeText() == text } == true) return source
        val note = org.jsoup.nodes.Element("blockquote").attr("data-pdf-note",java.util.UUID.randomUUID().toString())
        note.appendElement("a").attr("href","#").attr("data-asset",assetId).attr("data-page",page.toString()).text("$label · PDF 第 $page 页")
        if (quote.isNotEmpty()) note.appendElement("q").text(quote)
        note.appendElement("p").text(text)
        if (group != null) {
            val end = group.endSourceRange()
            require(end.isTracked) { "无法定位 PDF 组" }
            return source.replaceRange(end.start().pos(),end.start().pos(),note.outerHtml())
        }
        val section = org.jsoup.nodes.Element("section").attr("data-pdf-group",java.util.UUID.randomUUID().toString())
        section.appendElement("p").attr("data-pdf-version","").appendElement("a").attr("href","#").attr("data-asset",assetId).text(label)
        section.appendChild(note)
        val images = body.select("img[data-asset]").filter { it.attr("data-asset") == assetId }
        require(images.size <= 1) { "此 PDF 在卡片内出现多次，请先选择版本组" }
        val image = images.singleOrNull()?.sourceRange()
        if (image != null && image.isTracked) return source.replaceRange(image.start().pos(),image.end().pos(),section.outerHtml())
        val at = body.endSourceRange().takeIf { it.isTracked }?.start()?.pos() ?: source.length
        return source.replaceRange(at,at,section.outerHtml())
    }

    fun apply(source: String, op: JSONObject): String {
        val key = if (op.has("note")) "note" else "date"
        require(op.length() == 1) { "此标注操作只接受 $key 字段，请选择唯一的单行原文" }
        val doc = Parser.htmlParser().setTrackPosition(true).parseInput(source, "")
        return annotate(source, doc.body(), source.indices, key, op.getString(key))
    }

    internal fun annotate(source: String, body: org.jsoup.nodes.Element, region: IntRange, key: String, phrase: String): String {
        require(phrase.isNotBlank() && phrase.none { it in "<>\r\n" }) { "请选择单行原文" }
        val matches = mutableListOf<Int>()
        for (node in body.nodeStream().filter { it is TextNode }.iterator()) {
            val parent = node.parent() as? org.jsoup.nodes.Element ?: continue
            if (parent.closest("script,style,code,pre,svg,card-date," + CardComponentCapabilities.privacyContainers) != null) continue
            val range = node.sourceRange()
            if (!range.isTracked) continue
            val start = maxOf(region.first, range.startPos())
            val end = minOf(region.last + 1, range.endPos())
            if (start >= end) continue
            val raw = source.substring(start, end)
            var offset = raw.indexOf(phrase)
            while (offset >= 0) {
                matches.add(start + offset)
                offset = raw.indexOf(phrase,offset + 1)
            }
        }
        require(matches.size == 1) { "请选择唯一且尚未标注的源码文字" }
        val tag = if (key == "note") "card-private" else "card-date"
        val start = matches.single()
        val end = start + phrase.length
        if (key == "note" && start >= 6 && source.substring(start-6,start) == "{note:" && source.getOrNull(end) == '}') {
            return source.replaceRange(start-6,end+1,"<$tag>$phrase</$tag>")
        }
        return source.replaceRange(start,end,"<$tag>$phrase</$tag>")
    }
}
