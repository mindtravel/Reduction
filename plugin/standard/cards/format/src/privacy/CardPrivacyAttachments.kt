package com.mindtravel.reduction.plugin.standard.cards.format.privacy

import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.format.CardAssetReferences
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponentCapabilities
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.format.CardResourceAddress
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/** Pure CARD projection: an original hidden by a container cannot re-enter through another reference. */
object CardPrivacyAttachments {
    private const val ORIGIN = "data-card-derived-from"
    private const val RESOURCES = "img,audio,video,source,a"
    private val fullHtml = Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE)

    fun project(source: String, public: String, markdown: Boolean = false,
                originalHashes: Map<String, String> = emptyMap()): String {
        if (source == public) return public
        val author = Jsoup.parse(if (markdown) CardDocument.from(source) else source).apply { outputSettings().prettyPrint(false) }
        val result = Jsoup.parse(if (markdown) CardDocument.from(public) else public).apply { outputSettings().prettyPrint(false) }
        fun groups(root: Element) = root.select("figure[$ORIGIN]").groupBy { it.attr(ORIGIN) }
        val originalGroups = groups(author)
        val publicGroups = groups(result)
        val blocked = linkedSetOf<String>()
        val entirelyPrivate = linkedSetOf<String>()
        for (element in author.select(RESOURCES)) {
            if (element.closest(CardComponentCapabilities.privacyContainers) == null) continue
            val id = CardAssetReferences.storeId(element) ?:
                listOf("data-attachment", "src", "href").firstNotNullOfOrNull { CardResourceAddress.attachmentId(element.attr(it)) }
            id?.let { blocked += it; entirelyPrivate += it }
        }
        for ((id, copies) in originalGroups) {
            if (!CardArchive.isStandardAttachmentId(id)) continue
            if (copies.map(Element::outerHtml) != publicGroups[id].orEmpty().map(Element::outerHtml)) blocked += id
            if (copies.any { it.closest(CardComponentCapabilities.privacyContainers) != null }) { blocked += id; entirelyPrivate += id }
        }
        if (blocked.isEmpty()) return public
        val privateHashes = blocked.mapNotNull(originalHashes::get).toSet()
        val aliases = originalHashes.filterValues { it in privateHashes }.keys
        entirelyPrivate += aliases - blocked
        blocked += aliases
        var changed = false

        for (id in blocked) {
            // Only a figure that actually carried a privacy boundary proves what may remain.
            // A text search cannot recognize a privately marked image, SVG or media component.
            val safeCopies = originalGroups[id].orEmpty().filter { it.select(CardComponentCapabilities.privacyContainers).isNotEmpty() }.map { original ->
                original.clone().apply { select(CardComponentCapabilities.privacyContainers).remove() }
            }
            for (copy in publicGroups[id].orEmpty()) {
                if (id in entirelyPrivate || safeCopies.isNotEmpty() && safeCopies.none { provenExcerpt(copy, it) }) {
                    copy.remove()
                    changed = true
                }
            }
        }
        for (element in result.select(RESOURCES)) {
            if (element.root() !== result) continue
            val id = CardAssetReferences.storeId(element) ?:
                listOf("data-attachment", if (element.normalName() == "a") "href" else "src")
                    .firstNotNullOfOrNull { CardResourceAddress.attachmentId(element.attr(it)) }
            if (id !in blocked) continue
            changed = true
            when (element.normalName()) {
                "a" -> element.remove()
                "img", "audio", "video", "source" -> {
                    val figure = element.parent()
                    if (figure?.normalName() == "figure" && !figure.hasAttr(ORIGIN)) figure.remove()
                    else element.remove()
                }
            }
        }
        for (figure in result.select("figure[$ORIGIN]")) {
            if (figure.attr(ORIGIN) !in blocked) continue
            changed = true
            figure.removeAttr(ORIGIN)
            figure.select("[data-card-source]").attr("data-card-source", "")
        }
        require(!markdown || !changed) { "Markdown 的私密原件在其他位置仍被引用，请先导入 CARD 再公开导出" }
        val html = if (!changed) public else if (fullHtml.containsMatchIn(public)) result.outerHtml() else result.body().html()
        return html
    }

    private fun shape(node: Node): String = when (node) {
        is TextNode -> "text:" + node.wholeText
        is Element -> node.normalName() + node.attributes().asList().sortedBy { it.key }
            .joinToString(prefix = "[", postfix = "]") { it.key + "=" + it.value } +
            node.childNodes().joinToString(prefix = "{", postfix = "}", transform = ::shape)
        else -> node.outerHtml()
    }

    /** An unchanged safe figure, or an ordered subset of its complete public child components. */
    private fun provenExcerpt(candidate: Element, safe: Element): Boolean {
        if (candidate.normalName() != safe.normalName() ||
            candidate.attributes().asList().associate { it.key to it.value } !=
            safe.attributes().asList().associate { it.key to it.value }) return false
        val allowed = safe.childNodes().filterNot { it is TextNode && it.isBlank }.map(::shape)
        var cursor = 0
        for (child in candidate.childNodes().filterNot { it is TextNode && it.isBlank }) {
            val expected = shape(child)
            while (cursor < allowed.size && allowed[cursor] != expected) cursor++
            if (cursor == allowed.size) return false
            cursor++
        }
        return true
    }
}
