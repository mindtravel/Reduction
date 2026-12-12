package com.mindtravel.reduction.runtime.chat.cards

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Link
import org.commonmark.parser.Parser

/** Card targets are issued by the host. Code samples and plain text are not clickable links. */
object CardLinkMarkdown {
    private val parser = Parser.builder().build()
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
