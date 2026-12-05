package com.mindtravel.reduction.runtime.api.search

/** One page a web search found. */
data class SearchResult(
    val title: String,
    val url: String,
    val summary: String,
    /** The page's own text when the provider returned it; empty otherwise. */
    val content: String = ""
)

/** What the model may ask for: the words and how many results. Provider, address and key are the host's. */
data class SearchRequest(
    val query: String,
    val count: Int = 5
) {
    init {
        require(query.isNotBlank()) { "query 为空" }
        require(query.codePointCount(0, query.length) in 1..128) { "query 需要 1 到 128 个 Unicode 字符" }
        require(count in 1..50) { "count 需要 1 到 50" }
    }
}
