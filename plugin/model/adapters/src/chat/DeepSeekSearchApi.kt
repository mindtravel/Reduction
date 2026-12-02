package com.mindtravel.reduction.model.adapters.chat

import com.mindtravel.reduction.model.chat.SearchGateway
import com.mindtravel.reduction.model.chat.SearchResult

import com.mindtravel.reduction.model.adapters.DeepSeekHttp
import com.mindtravel.reduction.model.search.decodeDeepSeekSearchResults
import com.mindtravel.reduction.search.SearchRequest
import org.json.JSONObject

class DeepSeekSearchApi(private val http: DeepSeekHttp) : SearchGateway {

    override fun search(apiKey: String, query: String, count: Int): List<SearchResult> {
        val request = SearchRequest(query, count)
        val body = JSONObject().apply {
            put("query", request.query)
            put("count", request.count)
            put("need_content", false)
        }
        val response = http.postJson("/v1/tools/search", apiKey, body)
        return decodeDeepSeekSearchResults(response)
    }
}
