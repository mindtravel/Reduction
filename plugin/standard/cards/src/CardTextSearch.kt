package com.mindtravel.reduction.plugin.standard.cards

/**
 * Keyword matching for card lookup. A word matches as a substring. A word that is not found whole
 * still matches when its Latin and Chinese runs are each found, and a long Chinese run may itself be
 * found as pieces of two or more characters: "机器学习论文" finds a card that mentions "机器学习" and
 * "论文" apart, since Chinese puts no spaces between words. Text is compared case-insensitively.
 */
internal object CardTextSearch {
    private val separators = Regex("[\\s/·，。、：:；;！!？?（）()【】\\[\\]「」\"'“”‘’,]+")

    fun words(query: String): List<String> = query.split(separators).filter(String::isNotBlank).map(::fold).distinct()

    /** Case folding that keeps every index, so a hit in folded text points into the original. */
    fun fold(text: String): String = String(CharArray(text.length) { Character.toLowerCase(text[it]) })

    private fun han(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    /** Pieces of a Chinese [run] of two or more characters that are all in [text], longest first, or null. */
    private fun cover(text: String, run: String): List<String>? {
        if (run.length < 4 || run.any { text.indexOf(it) < 0 }) return null
        val from = IntArray(run.length + 1) { -1 }
        from[0] = 0
        for (end in 2..run.length) for (start in 0..end - 2) {
            if (from[start] >= 0 && text.contains(run.substring(start, end))) { from[end] = start; break }
        }
        if (from[run.length] < 0) return null
        val pieces = ArrayList<String>()
        var end = run.length
        while (end > 0) { pieces.add(0, run.substring(from[end], end)); end = from[end] }
        return pieces
    }

    /** The parts of [word] found in [text] when the word is not found whole, or null. */
    private fun parts(text: String, word: String): List<String>? {
        val out = ArrayList<String>()
        var i = 0
        while (i < word.length) {
            val chinese = han(word[i])
            var end = i
            while (end < word.length && han(word[end]) == chinese) end++
            val run = word.substring(i, end)
            out += if (text.contains(run)) listOf(run) else if (chinese) cover(text, run) ?: return null else return null
            i = end
        }
        return out.takeIf { it.size > 1 }
    }

    /** 2 for the whole word, 1 for all of its parts, 0 for no match. */
    fun strength(folded: String, word: String): Int = when {
        folded.contains(word) -> 2
        parts(folded, word) != null -> 1
        else -> 0
    }

    /** Where the first word, or else the first part of one, occurs in [folded]. */
    fun firstHit(folded: String, words: List<String>): Int {
        for (word in words) folded.indexOf(word).let { if (it >= 0) return it }
        for (word in words) parts(folded, word)?.firstOrNull()?.let { return folded.indexOf(it) }
        return -1
    }

    /** About [width] characters of [plain] around [at], on one line. */
    fun snippet(plain: String, at: Int, width: Int = 80): String {
        val start = maxOf(0, minOf(at - width / 3, plain.length - width))
        val end = minOf(plain.length, start + width)
        return (if (start > 0) "…" else "") + plain.substring(start, end).trim() + (if (end < plain.length) "…" else "")
    }

    private val hidden = Regex("(?is)<(script|style|head|template)\\b.*?</\\1\\s*>|<!--.*?-->")
    private val tag = Regex("(?s)<[^>]*>")
    private val entity = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z]{2,8});")
    private val markdownLink = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
    private val markdownMarks = Regex("(?m)^\\s{0,3}(?:#{1,6}\\s+|>\\s?|[-*+]\\s+|\\d+[.)]\\s+)|[*`~]{1,3}|^\\s*[-=|: ]{3,}$")
    private val spaces = Regex("\\s+")
    private val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

    /** The words a reader sees: no tags, entities decoded, Markdown marks dropped, whitespace collapsed. */
    fun plainText(document: String): String {
        val text = tag.replace(hidden.replace(document, " "), " ")
        val decoded = entity.replace(text) { m ->
            val name = m.groupValues[1]
            when {
                name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)
                name.startsWith("#") -> name.substring(1).toIntOrNull()
                else -> null
            }?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: named[name] ?: m.value
        }
        return spaces.replace(markdownMarks.replace(markdownLink.replace(decoded, "$1"), " "), " ").trim()
    }
}
