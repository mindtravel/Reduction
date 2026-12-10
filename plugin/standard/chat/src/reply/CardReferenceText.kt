package com.mindtravel.reduction.plugin.standard.chat.reply

/**
 * A card reference is navigation, not text: the target stays internal and only the name is
 * shown or spoken. Canonical `[name](#card=id)` links keep their name; a bare `#card=id` token
 * has no name to keep and disappears. Code is untouched in the body and dropped from speech,
 * because neither a reader nor a listener should receive a formula, a command or an id.
 */
object CardReferenceText {
    private val bareCard = Regex("""(?<!\])[ \t]*[（(]?[ \t]*#card=[^\s()（）<>"，。；;、\[\]]+[ \t]*[）)]?""")
    private val anyMarkdownLink = Regex("""!?\[[^\]\r\n]*]\([^)\r\n]*\)""")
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
        value = bareCard.replace(value, " ")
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
        val kept = mutableListOf<String>()
        val masked = anyMarkdownLink.replace(text) { match ->
            "\u0001${kept.size}\u0002".also { kept += match.value }
        }
        var value = bareCard.replace(masked, " ")
        value = Regex("""[ \t]{2,}""").replace(value, " ")
        value = Regex("""[ \t]+([，。；：！？、,.!?;:])""").replace(value, "$1")
        kept.forEachIndexed { index, link -> value = value.replace("\u0001$index\u0002", link) }
        return value
    }

    /** Remove bare targets from everything except fenced and inline code, which stay byte-identical. */
    private fun mapOutsideCode(text: String): String {
        val normalized = text.replace("\r\n", "\n")
        val out = StringBuilder()
        var fence = false
        for (line in normalized.split('\n')) {
            if (line.trimStart().startsWith("```")) {
                fence = !fence
                out.append(line).append('\n')
                continue
            }
            if (fence) {
                out.append(line).append('\n')
                continue
            }
            val spans = inlineCode.findAll(line).toList()
            var cursor = 0
            for (span in spans) {
                out.append(stripBare(line.substring(cursor, span.range.first)))
                out.append(span.value)
                cursor = span.range.last + 1
            }
            out.append(stripBare(line.substring(cursor)))
            out.append('\n')
        }
        return if (normalized.endsWith('\n')) out.toString() else out.toString().dropLast(1)
    }
}
