package com.mindtravel.reduction.plugin.standard.chat.reply

/**
 * A card reference is navigation, not text: the target stays internal and only the name is
 * shown or spoken. Canonical `[name](#card=id)` links keep their name; a bare `#card=id` token
 * has no name to keep and disappears. Code is untouched in the body and dropped from speech,
 * because neither a reader nor a listener should receive a formula, a command or an id.
 */
object CardReferenceText {
    private val bareCard = Regex("""(?<![\]\[])[ \t]*[（(]?[ \t]*(?<!\[)(?<!\]\()#card=[^\s()（）<>"，。；;、\[\]]+[ \t]*[）)]?""")
    private val escapedPunctuation = Regex("""\\([!-/:-@\[-`{-~])""")
    private val fencedCode = Regex("""(?s)```.*?```""")
    private val inlineCode = Regex("""(`+)(?:(?!\1).)*?\1""")
    private val markdownLink = Regex("""!?\[((?:\\.|[^\]\\])*)]\([^)]*\)""")
    private val latex = Regex("""\$\$?[^$]*\$\$?|\\.+?\{[^}]*}""")
    private val html = Regex("""<[^>]+>""")
    private val markdownMarkers = Regex("""(?m)^\s{0,3}(?:[#>]+[ \t]?|[-*+][ \t]|\d+[.)][ \t])|[*_~`|]+""")
    private val whitespace = Regex("""[\s\u0000-\u001f\u007f]+""")
    private val trailingEllipsis = Regex("""[.…]{2,}[ \t]*$""")

    /** Text that will be displayed: bare targets go, canonical links keep their name. */
    fun body(text: String): String {
        if (!text.contains("#card=")) return text
        return mapOutsideCode(text)
    }

    /** Text that will be read aloud: names only, with no markup, code, formula or link target. */
    fun speech(text: String): String {
        var value = text.replace("\r\n", "\n")
        value = fencedCode.replace(value, " ")
        value = inlineCode.replace(value, " ")
        value = markdownLink.replace(value, "$1")
        value = latex.replace(value, " ")
        value = html.replace(value, " ")
        value = stripBare(value)
        value = value.lines().filterNot { line ->
            val bars = line.count { it == '|' }
            bars >= 2 || line.trim().matches(Regex("""\|?[\s:-]+\|[\s:|-]*"""))
        }.joinToString(" ")
        value = markdownMarkers.replace(value, " ")
        value = escapedPunctuation.replace(value, "$1")
        value = Regex("""[ \t]*personal[ \t]*卡片[ \t]*""", RegexOption.IGNORE_CASE).replace(value, "卡片")
        value = whitespace.replace(value, " ").trim()
        value = trailingEllipsis.replace(value, "").trim()
        return value
    }

    /** A canonical link's own target follows `](`, so that one target stays; every other bare target goes. */
    private fun stripBare(text: String): String {
        if (!bareCard.containsMatchIn(text)) return text
        val out = StringBuilder()
        var cursor = 0
        for (match in bareCard.findAll(text)) {
            out.append(text, cursor, match.range.first)
            val before = if (match.range.first > 0) text[match.range.first - 1] else '\u0000'
            val after = if (match.range.last + 1 < text.length) text[match.range.last + 1] else '\u0000'
            val separatedBySpace = match.value.let { it.isNotEmpty() && (it.first().isWhitespace() || it.last().isWhitespace()) }
            val joinsWords = !before.isWhitespace() && !after.isWhitespace() &&
                before != '\u0000' && after != '\u0000' &&
                !isClosingPunctuation(after) && !isOpeningPunctuation(before)
            if (separatedBySpace && joinsWords) out.append(' ')
            cursor = match.range.last + 1
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }

    private fun isClosingPunctuation(char: Char): Boolean = char in "，。；：！？、,.!?;:)]}）】》」』"

    private fun isOpeningPunctuation(char: Char): Boolean = char in "([{（【《「『"

    /** Remove bare targets from everything except fenced and inline code, which stay byte-identical. */
    private fun mapOutsideCode(text: String): String {
        val out = StringBuilder(text.length)
        var fence = false
        var index = 0
        while (index < text.length) {
            var end = index
            while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
            var next = end
            if (next < text.length) {
                next += if (text[next] == '\r' && next + 1 < text.length && text[next + 1] == '\n') 2 else 1
            }
            val line = text.substring(index, end)
            val ending = text.substring(end, next)
            if (line.trimStart().startsWith("```")) {
                fence = !fence
                out.append(line)
            } else if (fence) {
                out.append(line)
            } else {
                val spans = inlineCode.findAll(line).toList()
                var cursor = 0
                for (span in spans) {
                    out.append(stripBare(line.substring(cursor, span.range.first)))
                    out.append(span.value)
                    cursor = span.range.last + 1
                }
                out.append(stripBare(line.substring(cursor)))
            }
            out.append(ending)
            index = next
        }
        return out.toString()
    }
}
