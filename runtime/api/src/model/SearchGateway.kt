package com.mindtravel.reduction.runtime.api.model

typealias SearchResult = com.mindtravel.reduction.runtime.api.search.SearchResult

/** One web search at a model provider, with the key the host resolved for it. */
interface SearchGateway {
    fun search(apiKey: String, query: String, count: Int = 5): List<SearchResult>
}
