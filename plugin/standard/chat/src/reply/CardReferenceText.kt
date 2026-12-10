package com.mindtravel.reduction.plugin.standard.chat.reply

/**
 * A card reference is navigation, not text: the target stays internal and only the name is
 * shown or spoken. Canonical `[name](#card=id)` links keep their name; a bare `#card=id` token
 * has no name to keep and disappears. Code is untouched in the body and dropped from speech,
 * because neither a reader nor a listener should receive a formula, a command or an id.
 */
object CardReferenceText {
    private val bareCard = Regex("""(?<![\]\[])[ \t]*[（(]?[ \t]*(?<!\[)#card=[^\s()（）<>"，。；;、\[\]]+[ \t]*[）)]?""")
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
    fun body(text: String): String = mapOutsideCode(text)

    /** Text that will be read aloud: names only, with no markup, code, formula or link target. */
    fun speech(text: String): String {
        var value = text.replace("\r\n", "\n")
        value = fencedCode.replace(value, " ")
        value = inlineCode.replace(value, " ")
        value = markdownLink.replace(value, "$1")
        value = latex.replace(value, " ")
        value = html.replace(value, " ")
        value = removeBare(value)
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

    /** Remove bare targets while keeping canonical card links, which the renderer turns into their name. */
    private fun stripBare(text: String): String {
        val out = StringBuilder()
        var cursor = 0
        for (link in markdownLink.findAll(text)) {
            out.append(removeBare(text.substring(cursor, link.range.first)))
            out.append(link.value)
            cursor = link.range.last + 1
        }
        out.append(removeBare(text.substring(cursor)))
        return out.toString()
    }

    /** A bare target becomes a space; text without one keeps every byte, repeated spaces included. */
    private fun removeBare(text: String): String {
        if ("#card=" !in text) return text
        var value = bareCard.replace(text, " ")
        value = Regex("""[ \t]{2,}""").replace(value, " ")
        return Regex("""[ \t]+([，。；：！？、,.!?;:])""").replace(value, "$1")
    }

    /** Remove bare targets from everything except fenced and inline code, which stay byte-identical. */
    private fun mapOutsideCode(text: String): String {
        val lines = text.replace("\r\n", "\n").split('\n').toMutableList()
        var fence = false
        for (index in lines.indices) {
            val line = lines[index]
            if (line.trimStart().startsWith("```")) {
                fence = !fence
                continue
            }
            if (fence) continue
            val spans = inlineCode.findAll(line).toList()
            val out = StringBuilder()
            var cursor = 0
            for (span in spans) {
                out.append(stripBare(line.substring(cursor, span.range.first)))
                out.append(span.value)
                cursor = span.range.last + 1
            }
            out.append(stripBare(line.substring(cursor)))
            lines[index] = out.toString()
        }
        return lines.joinToString("\n")
    }
}
