package com.mindtravel.reduction.card

import com.mindtravel.reduction.feature.chat.data.CardAnnotation
import com.mindtravel.reduction.card.privacy.CardPrivacy
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/** Scoped authoring uses the same privacy-marker grammar as standalone public projection. */
internal object CardComponentAnnotations {
    private const val privateTags = "card-private,span[data-card-privacy]"

    /** Plain historical annotations remain editable after containers become directory entries. */
    fun replaceSelected(source: String, selected: Element, change: JSONObject): String? {
        if (!CardPrivacyComponents.isContainer(selected) || selected.childNodes().singleOrNull() !is TextNode) return null
        require(change.has("text") && change.keys().asSequence().all { it in setOf("ref", "target", "block", "old", "text") }) {
            "纯文字隐私标注需要 text，可用 old 限定原句"
        }
        val value = (selected.childNode(0) as TextNode).wholeText
        val old = when {
            change.has("old") -> change.cardString("old")
            change.has("target") -> change.cardString("target").trim()
            else -> value
        }
        val at = value.indexOf(old)
        require(old.isNotEmpty() && at >= 0 && value.indexOf(old, at + old.length) < 0) { "原句未唯一匹配私人标注" }
        val next = value.replaceRange(at, at + old.length, change.cardString("text"))
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val region = bounds(selected)
        return validate(source.replaceRange(region.opening, region.closing, next))
    }

    fun note(source: String, body: Element, region: IntRange, phrase: String): String {
        require(phrase.isNotBlank() && phrase.none { it in "<>\r\n" }) { "请选择一段单行原文" }
        val first = source.indexOf(phrase, region.first)
        require(first >= 0 && first + phrase.length - 1 <= region.last) { "指定范围找不到这段原文，请读取当前正文逐字复制。" }
        val later = source.indexOf(phrase, first + phrase.length)
        require(later < 0 || later + phrase.length - 1 > region.last) { "指定范围匹配多次，请延长原文或用 ref 限定组件。" }
        return validate(CardAnnotation.annotate(source, body, region, "note", phrase))
    }

    fun replace(source: String, body: Element, change: JSONObject, label: String): String? {
        if (label.isEmpty() || !change.has("text") || change.keys().asSequence().any { it !in setOf("target", "old", "text") })
            return null
        val candidates = body.select(privateTags).filter {
            it.childNodes().singleOrNull() is TextNode && it.wholeText().contains(label)
        }
        val exact = candidates.filter { it.wholeText() == label }
        if (candidates.isEmpty()) return null
        val match = exact.ifEmpty { candidates }.singleOrNull()
            ?: throw IllegalArgumentException("短目标匹配多条私人标注，请使用完整私人标注原文")
        val node = match.childNodes().singleOrNull() as? TextNode
            ?: throw IllegalArgumentException("私人标注需为单行纯文字")
        val old = if (change.has("old")) change.cardString("old") else label
        val text = change.cardString("text")
        val value = node.wholeText
        val position = value.indexOf(old)
        require(old.isNotEmpty() && position >= 0 && value.indexOf(old, position + old.length) < 0 && text.none { it in "\r\n" }) {
            "请提供私人标注里唯一的一段原文和单行替换文字"
        }
        require(exact.isNotEmpty() || textNodes(body).count { it.wholeText.contains(label) } == 1) {
            "短目标出现在多个位置，请用完整私人标注原文"
        }
        val region = bounds(match)
        val escaped = value.replaceRange(position, position + old.length, text)
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return validate(source.replaceRange(region.opening, region.closing, escaped))
    }

    private fun textNodes(root: Element): Sequence<TextNode> = root.nodeStream().iterator().asSequence().filterIsInstance<TextNode>()

    private fun validate(document: String): String {
        CardPrivacy.validateHtml(document)
        return document
    }
}
