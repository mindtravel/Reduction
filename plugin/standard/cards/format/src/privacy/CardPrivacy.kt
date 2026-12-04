package com.mindtravel.reduction.plugin.standard.cards.format.privacy

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.parser.Parser
import java.util.Locale
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans

/** Pure CARD privacy grammar. Offsets address the supplied UTF-16 source, with exclusive ends. */
object CardPrivacy {
    data class PrivateRange(val start: Int, val opening: Int, val closing: Int, val end: Int, val legacy: Boolean)
    data class Analysis(val ranges: List<PrivateRange>) {
        val hasPrivate: Boolean get() = ranges.isNotEmpty()
    }

    fun validateHtml(source: String) { inspectHtml(source) }
    fun hasPrivateHtml(source: String): Boolean = inspectHtml(source).hasPrivate

    @JvmOverloads fun projectHtml(source: String, rejectMarked: Boolean = false): String =
        project(source, inspectHtml(source), rejectMarked)

    /** Markdown code and escaped literals are inert; source spans retain the authored offsets. */
    fun inspectMarkdown(source: String): Analysis = inspectHtml(markdownMask(source))
    fun validateMarkdown(source: String) { inspectMarkdown(source) }
    fun hasPrivateMarkdown(source: String): Boolean = inspectMarkdown(source).hasPrivate
    @JvmOverloads fun projectMarkdown(source: String, rejectMarked: Boolean = false): String =
        project(source, inspectMarkdown(source), rejectMarked)

    private fun markdownMask(source: String): String {
        val protected = BooleanArray(source.length)
        val tree = org.commonmark.parser.Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build().parse(source)
        fun positions(node: org.commonmark.node.Node, action: (Int) -> Unit) {
            for (span in node.sourceSpans) for (index in span.inputIndex until span.inputIndex + span.length) action(index)
        }
        fun visit(node: org.commonmark.node.Node) {
            when (node) {
                is Code, is FencedCodeBlock, is IndentedCodeBlock, is Image -> positions(node) { protected[it] = true }
                is Link -> {
                    val content = mutableListOf<org.commonmark.node.SourceSpan>()
                    var child = node.firstChild
                    while (child != null) { content.addAll(child.sourceSpans); child = child.next }
                    positions(node) { at ->
                        if (content.none { at >= it.inputIndex && at < it.inputIndex + it.length }) protected[at] = true
                    }
                }
                is Text -> positions(node) { at ->
                    if (source[at] == '<') {
                        var before = at - 1
                        while (before >= 0 && source[before] == '\\') before--
                        if ((at - before - 1) % 2 == 1) protected[at] = true
                    }
                }
            }
            var child = node.firstChild
            while (child != null) { visit(child); child = child.next }
        }
        visit(tree)
        return source.toCharArray().also { masked ->
            for (index in masked.indices) if (protected[index] && masked[index] != '\n' && masked[index] != '\r') masked[index] = ' '
        }.concatToString()
    }

    private fun project(source: String, analysis: Analysis, reject: Boolean): String {
        require(!reject || !analysis.hasPrivate) { "卡片含私密内容，当前隐私规则禁止公开导出" }
        if (!analysis.hasPrivate) return source
        val result = StringBuilder(source.length)
        var offset = 0
        for (range in analysis.ranges) {
            if (range.start < offset) continue // An outer container already removes this child.
            result.append(source, offset, range.start)
            offset = range.end
        }
        return result.append(source, offset, source.length).toString()
    }

    fun inspectHtml(source: String): Analysis {
        val doc = parseHtml(source)
        val nodes = doc.nodeStream().iterator().asSequence().toList()
        val rawEnds = nodes.filterIsInstance<Element>().filter {
            it.normalName() in rawText && it.sourceRange().isTracked && !it.sourceRange().isImplicit
        }.associate { element ->
            val end = element.endSourceRange()
            val opening = element.sourceRange().endPos()
            // Jsoup 1.18 can reuse the script start offset for an explicit end
            // after double-escaped script data. Its data-node range remains exact.
            val dataEnd = element.childNodes().map { it.sourceRange() }.filter { it.isTracked }
                .maxOfOrNull { it.endPos() } ?: opening
            val closing = if (!end.isTracked || end.isImplicit) source.length else
                end.startPos().takeIf { it >= opening } ?: dataEnd
            valid(closing >= opening && closing <= source.length, opening, "无法确认原始文本元素边界")
            element.sourceRange().startPos() to closing
        }
        val markupEnds = nodes.filter { it.nodeName() in setOf("#comment", "#doctype", "#cdata", "#declaration") &&
            it.sourceRange().isTracked && !it.sourceRange().isImplicit
        }.associate { it.sourceRange().startPos() to it.sourceRange().endPos() }
        val tokens = scan(source, rawEnds, markupEnds)
        val starts = tokens.filter { !it.closing && it.private }
        val endings = tokens.filter { it.closing && it.name == "card-private" }
        for (token in tokens) valid(!token.closing || token.attrs.none { it.first == "data-card-privacy" },
            token.start, "隐私属性不能出现在结束标签")
        val parsedPrivate = nodes.filterIsInstance<Element>().filter {
            (it.normalName() == "card-private" || it.hasAttr("data-card-privacy")) &&
                it.parents().none { parent -> parent.normalName() in rawText }
        }
        if (starts.isEmpty() && endings.isEmpty()) {
            valid(parsedPrivate.isEmpty(), parsedPrivate.firstOrNull()?.sourceRange()?.startPos() ?: 0,
                "无法确认隐私标签的原始边界")
            return Analysis(emptyList())
        }
        for (token in starts) {
            valid(token.complete && !token.malformed && !token.selfClosing, token.start, "隐私开始标签不完整")
            val attributes = token.attrs.filter { it.first == "data-card-privacy" }
            if (token.name == "card-private") valid(attributes.isEmpty(), token.start, "隐私容器不能同时使用旧标记")
            else {
                valid(token.name == "span" && attributes.size == 1, token.start, "旧隐私属性须唯一且属于 span")
                valid(Parser.unescapeEntities(attributes.single().second, true) in legacyTypes, token.start, "未知隐私类型")
            }
        }
        val authoredStarts = starts.map { it.start }.toSet()
        for (element in parsedPrivate) valid(element.sourceRange().startPos() in authoredStarts,
            element.sourceRange().startPos(), "无法确认隐私标签的原始边界")
        val elements = nodes.filterIsInstance<Element>().filter { it.sourceRange().isTracked && !it.sourceRange().isImplicit }
            .groupBy { it.sourceRange().startPos() }
        val byStart = tokens.associateBy { it.start }
        val pairedEndings = mutableSetOf<Int>()
        val ranges = starts.map { token ->
            val matches = elements[token.start].orEmpty().filter { it.normalName() == token.name }
            valid(matches.size == 1, token.start, "解析器改变了隐私容器位置")
            val element = matches.single()
            val begin = element.sourceRange()
            val end = element.endSourceRange()
            valid(begin.endPos() == token.end && end.isTracked && !end.isImplicit && end.startPos() >= token.end,
                token.start, "隐私容器缺少原文中的结束标签")
            val closing = byStart[end.startPos()]
            valid(closing != null && closing.complete && !closing.malformed && closing.closing &&
                !closing.selfClosing && closing.name == token.name && closing.attrs.isEmpty() && closing.end == end.endPos(),
                end.startPos(), "隐私结束标签无效")
            pairedEndings += end.startPos()
            valid(element.parents().none { it.normalName() in foreignContexts }, token.start, "隐私容器不能放在非 HTML 上下文")
            valid(element.parent()?.normalName() !in restrictedParents, token.start, "请在完整组件外或单元格内部放置隐私容器")
            val region = PrivateRange(token.start, token.end, end.startPos(), end.endPos(), token.name != "card-private")
            // Compare authored containment with parsed containment, including foster-parented table text.
            for (node in nodes) {
                if (node === element) continue
                val span = node.sourceRange()
                if (!span.isTracked || span.isImplicit) continue
                val inside = span.startPos() >= region.opening && span.startPos() < region.closing
                val descendant = node.isWithin(element)
                valid(inside == descendant, span.startPos(), "解析器改变了隐私边界")
                if (inside) {
                    valid(span.endPos() <= region.closing, span.startPos(), "节点跨越隐私结束标签")
                    if (node is Element) {
                        val close = node.endSourceRange()
                        valid(!close.isTracked || close.isImplicit || close.endPos() <= region.closing,
                            span.startPos(), "组件结束标签跨越隐私边界")
                    }
                }
            }
            // A parent may be implicitly created (tbody), but the private node must not have
            // been relocated relative to an explicitly authored enclosing element.
            for (ancestor in element.parents()) {
                val start = ancestor.sourceRange()
                val finish = ancestor.endSourceRange()
                if (start.isTracked && !start.isImplicit) {
                    valid(start.endPos() <= region.start, region.start, "隐私容器与祖先标签交叉")
                    valid(!finish.isTracked || finish.isImplicit || finish.startPos() >= region.end,
                        region.start, "隐私容器跨越祖先结束标签")
                }
            }
            region
        }.sortedBy { it.start }
        for (ending in endings) valid(ending.start in pairedEndings, ending.start, "孤立的隐私结束标签")
        // Lexical containment catches repaired table insertion, even where the tree placed
        // both the private tag and its contents before the table.
        val privateByStart = ranges.associateBy { it.start }
        val stack = mutableListOf<Token>()
        for (token in tokens) {
            if (token.closing) {
                val at = stack.indexOfLast { it.name == token.name }
                if (at >= 0) {
                    for (removed in stack.subList(at, stack.size))
                        if (removed.private) valid(privateByStart.getValue(removed.start).closing == token.start,
                            token.start, "隐私标签交叉闭合")
                    stack.subList(at, stack.size).clear()
                }
            } else {
                if (token.private) {
                    valid(stack.none { it.name in foreignContexts }, token.start, "隐私容器不能放在非 HTML 上下文")
                    valid(stack.lastOrNull()?.name !in restrictedParents, token.start, "隐私容器位置不符合组件结构")
                }
                val htmlTag = elements[token.start].orEmpty().any {
                    it.elementIs(it.normalName(), "http://www.w3.org/1999/xhtml")
                }
                if (token.complete && token.name !in voidTags && (!token.selfClosing || htmlTag)) stack += token
            }
        }
        return Analysis(ranges)
    }

    private fun parseHtml(source: String): org.jsoup.nodes.Document {
        fun parse(value: String) = Parser.htmlParser().setTrackPosition(true).parseInput(value, "")
        val original = parse(source)
        val normalized = source.toCharArray()
        var changed = false
        for (element in original.getAllElements()) {
            val range = element.sourceRange()
            if (element.normalName() in voidTags || !element.elementIs(element.normalName(), "http://www.w3.org/1999/xhtml") ||
                !range.isTracked || range.isImplicit || range.endPos() < 2) continue
            val slash = range.endPos() - 2
            if (source[slash] == '/' && source[slash + 1] == '>') {
                // Browsers ignore the slash on non-void HTML tags. Jsoup treats
                // them as closed; align tree construction without changing offsets.
                normalized[slash] = ' '
                changed = true
            }
        }
        return if (changed) parse(normalized.concatToString()) else original
    }

    private fun Node.isWithin(ancestor: Element): Boolean =
        generateSequence(parentNode()) { it.parentNode() }.any { it === ancestor }

    private fun valid(condition: Boolean, position: Int, message: String) {
        require(condition) { "$message（字符位置 $position）" }
    }

    private data class Token(val name: String, val start: Int, val end: Int, val closing: Boolean,
                             val selfClosing: Boolean, val attrs: List<Pair<String, String>>,
                             val complete: Boolean, val malformed: Boolean) {
        val private: Boolean get() = name == "card-private" || attrs.any { it.first == "data-card-privacy" }
    }

    /** Token boundaries only; Jsoup owns HTML tree construction and implied element rules. */
    private fun scan(source: String, rawEnds: Map<Int, Int>, markupEnds: Map<Int, Int>): List<Token> {
        val tokens = mutableListOf<Token>()
        var offset = 0
        while (offset < source.length) {
            val start = source.indexOf('<', offset)
            if (start < 0) break
            if (start in markupEnds) {
                offset = markupEnds.getValue(start)
                valid(offset > start, start, "注释或声明的原始边界无效")
                continue
            }
            if (source.startsWith("<!", start) || source.startsWith("<?", start)) {
                val end = source.indexOf('>', start + 2)
                offset = if (end < 0) source.length else end + 1
                continue
            }
            val token = readToken(source, start)
            if (token == null) { offset = start + 1; continue }
            tokens += token
            offset = token.end
            // The parser owns script escaped/double-escaped and RCDATA states.
            // A lexical first-</script> search would misread nested literal examples.
            if (!token.closing && token.start in rawEnds) offset = rawEnds.getValue(token.start)
            valid(offset > start, start, "标签扫描未能前进")
        }
        return tokens
    }

    private fun readToken(source: String, start: Int): Token? {
        var offset = start + 1
        val closing = source.getOrNull(offset) == '/'
        if (closing) offset++
        if (source.getOrNull(offset)?.let { it in 'a'..'z' || it in 'A'..'Z' } != true) return null
        val nameStart = offset
        while (offset < source.length && !space(source[offset]) && source[offset] !in "/>") offset++
        val name = source.substring(nameStart, offset).lowercase(Locale.ROOT)
        val attrs = mutableListOf<Pair<String, String>>()
        var malformed = false
        var selfClosing = false
        var complete = false
        while (offset < source.length) {
            while (offset < source.length && space(source[offset])) offset++
            if (offset == source.length) break
            if (source[offset] == '>') { offset++; complete = true; break }
            if (source[offset] == '/' && source.getOrNull(offset + 1) == '>') {
                selfClosing = true; complete = true; offset += 2; break
            }
            if (source[offset] in "<\"'=/") { malformed = true; offset++; continue }
            val keyStart = offset
            while (offset < source.length && !space(source[offset]) && source[offset] !in "=/>\"'<") offset++
            if (offset == keyStart) { malformed = true; offset++; continue }
            val key = source.substring(keyStart, offset).lowercase(Locale.ROOT)
            while (offset < source.length && space(source[offset])) offset++
            var value = ""
            if (source.getOrNull(offset) == '=') {
                offset++
                while (offset < source.length && space(source[offset])) offset++
                val quote = source.getOrNull(offset)
                if (quote == '\'' || quote == '"') {
                    offset++
                    val valueStart = offset
                    while (offset < source.length && source[offset] != quote) offset++
                    value = source.substring(valueStart, offset)
                    if (offset < source.length) {
                        offset++
                        if (offset < source.length && !space(source[offset]) && source[offset] !in "/>") malformed = true
                    } else malformed = true
                } else {
                    val valueStart = offset
                    while (offset < source.length && !space(source[offset]) && source[offset] != '>') {
                        if (source[offset] in "<\"'=`") malformed = true
                        offset++
                    }
                    value = source.substring(valueStart, offset)
                    if (value.isEmpty()) malformed = true
                }
            }
            attrs += key to value
        }
        return Token(name, start, offset, closing, selfClosing, attrs, complete,
            malformed || source.substring(start, offset).contains('\u0000'))
    }

    private fun space(value: Char) = value in " \t\n\r\u000C"
    private val legacyTypes = setOf("note", "person", "relation", "chat", "uncertain")
    private val rawText = setOf("script", "style", "title", "textarea", "xmp", "iframe", "noembed", "noframes", "noscript", "plaintext")
    private val foreignContexts = setOf("svg", "math")
    private val restrictedParents = setOf("table", "thead", "tbody", "tfoot", "tr", "colgroup", "select", "option", "optgroup", "ul", "ol", "dl")
    private val voidTags = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
}

