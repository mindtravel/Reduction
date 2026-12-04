package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.search.SearchResult

/** A search the host has already bound to a provider and credential. Plugins never see the credential. */
fun interface SearchToolService {
    fun search(query: String): List<SearchResult>
}
