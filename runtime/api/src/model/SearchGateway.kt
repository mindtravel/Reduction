package com.mindtravel.reduction.runtime.api.model

/**
 * The old value type moved to the search capability package. Keeping the alias lets existing
 * adapter value construction compile while production execution migrates to the bound port.
 */
@Deprecated("Use com.mindtravel.reduction.runtime.api.search.SearchResult", ReplaceWith("com.mindtravel.reduction.runtime.api.search.SearchResult", "com.mindtravel.reduction.runtime.api.search.SearchResult"))
typealias SearchResult = com.mindtravel.reduction.runtime.api.search.SearchResult

/**
 * Legacy migration surface only. It accepts a raw key, so it must not be used for new wiring.
 * A bound [com.mindtravel.reduction.search.SearchService] is the production search port.
 */
@Deprecated("Use SearchService with an explicit SearchBinding factory; raw API keys are not allowed")
interface SearchGateway {
    fun search(apiKey: String, query: String, count: Int = 5): List<SearchResult>
}
