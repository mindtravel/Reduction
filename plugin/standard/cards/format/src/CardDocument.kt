package com.mindtravel.reduction.feature.chat.data

import com.mindtravel.reduction.card.CardAttachmentRoutes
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

    private fun wrap(fragment: String): String {
        val doc = Jsoup.parseBodyFragment(fragment)
        doc.outputSettings().prettyPrint(false)
        for (image in doc.select("img[src^=media:]")) {
            val ref = image.attr("src")
            val kind = CardAttachmentRoutes.legacyMarkdownMediaTag(ref)
            image.tagName(kind).attr("data-attachment", ref).removeAttr("src")
            if (kind != "img") image.attr("controls", "")
        }
        return "<!doctype html>\n" + doc.outerHtml()
    }
}
