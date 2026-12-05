package com.mindtravel.reduction.plugin.model.deepseek.search

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.api.search.SearchResult
import org.json.JSONObject

/**
 * The single production decoder for the DeepSeek Search envelope.
 *
 * An explicit `results: []` is a successful empty search. A missing or non-array `results`
 * field is a protocol failure, never an empty success. Keeping both the legacy adapter and the
 * bound provider on this function prevents the two entry points from drifting apart again.
 */
fun decodeDeepSeekSearchResults(response: JSONObject): List<SearchResult> {
    if (!response.has("results") || response.isNull("results"))
        throw ApiException("搜索响应缺少 results 字段")
    val items = response.optJSONArray("results")
        ?: throw ApiException("搜索响应 results 不是数组")
    return (0 until items.length()).map { index ->
        val item = items.optJSONObject(index)
            ?: throw ApiException("搜索响应 results[$index] 不是对象")
        val url = item.stringOrNull("url")?.takeIf { it.isNotBlank() }
            ?: throw ApiException("搜索响应 results[$index] 缺少 url")
        val title = item.stringOrNull("title")?.takeIf { it.isNotBlank() } ?: url
        val summary = item.stringOrNull("summary")?.takeIf { it.isNotBlank() }
            ?: item.stringOrNull("snippet")?.takeIf { it.isNotBlank() }
            ?: ""
        SearchResult(title = title, url = url, summary = summary,
            content = item.stringOrNull("content")?.trim().orEmpty())
    }
}
