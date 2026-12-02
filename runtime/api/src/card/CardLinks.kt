package com.mindtravel.reduction.runtime.api.card

/** Host-issued card addresses and their escaped Markdown link text. */
object CardLinks {
    fun href(id: String) = "#card=" + java.net.URLEncoder.encode(id,"UTF-8").replace("+","%20")
    private val punctuation = Regex("""[\\\[\]*_~\x60<>&!]""")

    fun label(title: String, href: String?): String {
        val label = punctuation.replace(title) { "\\" + it.value }
        return if (href != null && href.startsWith("#card=") && href.length > 6 &&
            href.none { it.isWhitespace() || it == '(' || it == ')' }) "[$label]($href)" else label
    }
}
