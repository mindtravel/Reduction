package com.mindtravel.reduction.plugin.standard.cards.format.privacy

import org.commonmark.node.Block
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.json.JSONObject
import org.jsoup.parser.Parser
import java.security.MessageDigest

/** Re-read a rendered component from its exact authored version, before presentation transforms. */
object CardPrivacyClipboard {
    fun resolve(source: String, selection: JSONObject): String {
        require(selection.keys().asSequence().toSet() == setOf("format", "start", "end", "sourceSha256")) { "复制定位格式无效，请刷新" }
        val format = selection.get("format") as? String ?: throw IllegalArgumentException("复制格式无效")
        require(format in setOf("html", "markdown")) { "复制格式无效" }
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        require(selection.get("sourceSha256") == digest) { "原文版本已变化，请重新选择" }
        val start = selection.get("start") as? Int ?: throw IllegalArgumentException("复制范围无效")
        val end = selection.get("end") as? Int ?: throw IllegalArgumentException("复制范围无效")
        require(start >= 0 && start < end && end <= source.length) { "复制范围无效" }
        val ranges = if (format == "html") CardPrivacy.inspectHtml(source).ranges else CardPrivacy.inspectMarkdown(source).ranges
        require(ranges.none { start >= it.start && end <= it.end }) { "所选组件属于私密内容" }
        require(ranges.none { start < it.end && end > it.start && !(start <= it.start && end >= it.end) }) { "复制范围跨越隐私边界" }
        val sourceDocument = Parser.htmlParser().setTrackPosition(true).parseInput(source, "")
        require(sourceDocument.getAllElements().none { element ->
            val opening=element.sourceRange(); val closing=element.endSourceRange()
            opening.isTracked && !opening.isImplicit && opening.startPos() <= start &&
                closing.isTracked && !closing.isImplicit && closing.endPos() >= end &&
                (element.hasAttr("hidden") || element.attr("aria-hidden") == "true" || element.hasAttr("data-card-private"))
        }) { "所选组件不可公开复制" }
        if (format == "html") {
            val document = sourceDocument
            val matching = document.getAllElements().filter { element ->
                val opening = element.sourceRange()
                val closing = element.endSourceRange()
                opening.isTracked && !opening.isImplicit && opening.startPos() == start &&
                    (if (element.tag().isEmpty) opening.endPos() else closing.takeIf { it.isTracked && !it.isImplicit }?.endPos()) == end
            }
            require(matching.size == 1) { "复制范围不对应一个原始组件" }
            val selected = matching.single()
            require((selected.parents() + selected).none { it.normalName() in setOf("script","style","template","noscript") ||
                it.hasAttr("hidden") || it.attr("aria-hidden") == "true" }) { "所选组件不可公开复制" }
        } else {
            val parser = org.commonmark.parser.Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create()))
                .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()
            val root = parser.parse(source)
            var found = false
            fun visit(node: org.commonmark.node.Node) {
                if (node is Block && node.sourceSpans.isNotEmpty()) {
                    val first = node.sourceSpans.minOf { it.inputIndex }
                    val last = node.sourceSpans.maxOf { it.inputIndex + it.length }
                    if (first == start && last == end) found = true
                }
                var child = node.firstChild
                while (child != null) { visit(child); child = child.next }
            }
            visit(root)
            // Raw HTML components in Markdown keep explicit authored boundaries.
            if (!found) {
                val parsed = Parser.htmlParser().setTrackPosition(true).parseInput(source, "")
                found = parsed.getAllElements().any { it.sourceRange().isTracked && !it.sourceRange().isImplicit &&
                    it.sourceRange().startPos() == start && it.endSourceRange().isTracked && !it.endSourceRange().isImplicit && it.endSourceRange().endPos() == end }
            }
            require(found) { "复制范围不对应一个原始 Markdown 组件" }
        }
        val selected = source.substring(start, end)
        return if (format == "html") CardPrivacy.projectHtml(selected) else CardPrivacy.projectMarkdown(selected)
    }
}
