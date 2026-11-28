package com.mindtravel.reduction.core.card

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Link
import org.commonmark.parser.Parser

/** Card targets are issued by the host. Code samples and plain text are not clickable links. */
object CardLinkMarkdown {
    fun href(id: String) = "#card=" + java.net.URLEncoder.encode(id,"UTF-8").replace("+","%20")
    private val parser = Parser.builder().build()
    private val punctuation = Regex("""[\\\[\]*_~\x60<>&!]""")

    fun label(title: String, href: String?): String {
        val label = punctuation.replace(title) { "\\" + it.value }
        return if (href != null && href.startsWith("#card=") && href.length > 6 &&
            href.none { it.isWhitespace() || it == '(' || it == ')' }) "[$label]($href)" else label
    }

    fun targets(text: String): Set<String> = buildSet {
        parser.parse(text).accept(object : AbstractVisitor() {
            override fun visit(link: Link) {
                if (link.destination.startsWith("#card=")) add(link.destination)
                visitChildren(link)
            }
        })
    }

    /** Keep an unverified reference's words while removing its local navigation target. */
    fun retainTargets(text: String, allowed: (String) -> Boolean): String {
        val document = parser.parse(text)
        val rejected = mutableListOf<Link>()
        document.accept(object : AbstractVisitor() {
            override fun visit(link: Link) {
                if (link.destination.startsWith("#card=") && !allowed(link.destination)) rejected += link
                visitChildren(link)
            }
        })
        if (rejected.isEmpty()) return text
        for (link in rejected) {
            while (link.firstChild != null) link.insertBefore(link.firstChild)
            link.unlink()
        }
        return org.commonmark.renderer.markdown.MarkdownRenderer.builder().build().render(document).trimEnd()
    }
}
