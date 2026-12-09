package com.mindtravel.reduction.plugin.standard.cards.format


import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.jsoup.Jsoup

/** Markdown enters at the import boundary. Existing CARD documents retain their exact bytes. */
object CardDocument {
    private val document = Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE)
    private val extensions = listOf(TablesExtension.create(), StrikethroughExtension.create())
    private val parser = Parser.builder().extensions(extensions).build()
    private val renderer = HtmlRenderer.builder().extensions(extensions).softbreak("<br>\n").build()

    private val markdownRenderer = HtmlRenderer.builder().extensions(extensions)
        .escapeHtml(true).sanitizeUrls(true).softbreak("<br>\n").build()

    /** Explicit Markdown import for external sources with no embedded active HTML. */
    fun fromMarkdown(source: String): String = wrap(markdownRenderer.render(parser.parse(source)))

    fun from(source: String): String {
        if (document.containsMatchIn(source)) return source
        return wrap(renderer.render(parser.parse(source)))
    }

    /** Stored cards are already CARD HTML. Markdown is only accepted through the explicit import path. */
    fun fromStored(source: String): String {
        require(document.containsMatchIn(source)) { "旧 CARD 正文未迁移，请先运行 CARD 迁移" }
        return source
    }

    /**
     * One-time stored-card migration. Markdown bodies become complete HTML and legacy
     * `media:` references gain the stable asset identity and the legacy mirror is removed;
     * unchanged sources keep their bytes.
     */
    fun canonicalStored(source: String): String {
        val html = from(source)
        if (!html.contains("data-attachment") && !html.contains("media:")) return html
        val parsed = Jsoup.parse(html).apply { outputSettings().prettyPrint(false) }
        var changed = html != source
        for (element in parsed.select("img,audio,video,source,a")) {
            if (element.hasAttr("data-asset")) {
                if (element.hasAttr("data-attachment")) {
                    element.removeAttr("data-attachment")
                    changed = true
                }
                continue
            }
            val attribute = if (element.normalName() == "a") "href" else "src"
            val legacy = if (element.hasAttr("data-attachment")) "data-attachment" else attribute
            val id = CardResourceAddress.attachmentId(element.attr(legacy)) ?: continue
            element.attr("data-asset", CardAssetIds.forStore(id))
            element.removeAttr("data-attachment")
            changed = true
        }
        return if (changed) "<!doctype html>\n" + parsed.outerHtml() else source
    }

    private fun wrap(fragment: String): String {
        val doc = Jsoup.parseBodyFragment(fragment)
        doc.outputSettings().prettyPrint(false)
        for (image in doc.select("img[src^=media:]")) {
            val ref = image.attr("src")
            val kind = CardAttachmentRoutes.legacyMarkdownMediaTag(ref)
            image.tagName(kind).attr("data-asset", CardAssetIds.forStore(ref.removePrefix("media:"))).removeAttr("src")
            if (kind != "img") image.attr("controls", "")
        }
        for (anchor in doc.select("a[href^=media:]")) {
            val ref = anchor.attr("href")
            anchor.attr("data-asset", CardAssetIds.forStore(ref.removePrefix("media:"))).removeAttr("href")
        }
        return "<!doctype html>\n" + doc.outerHtml()
    }
}
