package com.mindtravel.reduction.plugin.standard.cards.format


import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.UUID

/** One registered original becomes one insertable, portable CARD block. Bytes stay in the host's store. */
internal class CardAttachmentComponent(input: JSONObject) {
    private val id = input.cardString("id")
    private val name = input.cardString("name")
    private val text = if (input.has("text")) input.cardString("text") else null
    private val assetId = input.optString("assetId").takeIf { it.isNotEmpty() } ?: CardAssetIds.forStore(id)

    init {
        require(CardArchive.isStandardAttachmentId(id)) { "无效的 CARD 附件 ID" }
        require(CardAssetIds.isValid(assetId)) { "无效的 CARD 资产 ID" }
        require(name.isNotBlank() && name !in setOf(".", "..") &&
            name.none { it == '/' || it == '\\' || it.isISOControl() }) { "附件文件名无效" }
    }

    private val kind = CardAttachmentRoutes.classify(name, input.cardString("type"))

    val wantsText: Boolean get() = text == null && kind.takesText

    fun block(): Element {
        // data-asset is the stable, authored identity. The legacy media: mirror keeps existing
        // PersonalStore, PDF and pre-migration readers working until the asset manifest is stored.
        val link = Element("a").attr("data-asset", assetId).attr("data-attachment", "media:$id").text(name)
        val mediaGroup = kind.mediaGroup
        val result = when {
            mediaGroup != null -> cardMedia(id, "$mediaGroup/*", name, null)
                .appendChild(Element("figcaption").appendChild(link))
            kind == CardAttachmentRoutes.Kind.PDF -> pdfGroup(link)
            text == null || '\u0000' in text || kind == CardAttachmentRoutes.Kind.FILE -> Element("p").appendChild(link)
            kind == CardAttachmentRoutes.Kind.SOURCE -> sourceBlock(link, text)
            kind == CardAttachmentRoutes.Kind.MARKDOWN -> markdownBlock(link, text)
            else -> textBlock(link, text)
        }
        return compactCardComponent(result)
    }

    private fun pdfGroup(link: Element): Element = Element("section")
        .attr("data-pdf-group", UUID.randomUUID().toString()).attr("data-card-attachment-block", "")
        .appendChild(Element("h3").text(name))
        .appendChild(Element("p").attr("data-pdf-version", "").appendChild(link.attr("href", "#").text("原文")))

    private fun derivedFigure(): Element = Element("figure").attr("data-card-derived-from", id)

    private fun sourceBlock(link: Element, contents: String): Element = derivedFigure()
        .appendChild(Element("pre").attr("data-card-source", name)
            .appendChild(Element("code").appendText(contents)))
        .appendChild(Element("figcaption").appendChild(link.attr("download", name).text("原件")))

    private fun textBlock(link: Element, contents: String): Element {
        val paragraph = Element("p")
        contents.lineSequence().forEachIndexed { index, line ->
            if (index > 0) paragraph.appendElement("br")
            paragraph.appendText(line)
        }
        return derivedFigure().appendChild(Element("figcaption").appendChild(link)).appendChild(paragraph)
    }

    private fun markdownBlock(link: Element, contents: String): Element {
        val body = Jsoup.parse(CardDocument.fromMarkdown(contents)).body()
        // A reference from another document is not permission to claim a local CARD original.
        for (media in body.select("img,audio,video")) {
            if (media.normalName() == "img" && media.attr("src").startsWith("data:image/", ignoreCase = true)) continue
            media.replaceWith(Element("span").text(media.attr("alt").ifEmpty { "媒体" }))
        }
        for (anchor in body.select("a[href]")) {
            if (!externalLink.containsMatchIn(anchor.attr("href"))) anchor.removeAttr("href")
        }
        return derivedFigure().appendChild(Element("figcaption").appendChild(link)).appendChildren(body.childNodesCopy())
    }

    companion object {
        private val externalLink = Regex("^(?:https?://|mailto:)", RegexOption.IGNORE_CASE)
    }
}
