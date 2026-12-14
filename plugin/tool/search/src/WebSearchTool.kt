package com.mindtravel.reduction.plugin.tool.search

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceSearchBinding
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

class WebSearchTool(private val search: (String)->List<com.mindtravel.reduction.runtime.api.search.SearchResult>) : ChatTool {
    override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, resources = setOf(CapabilityResource.NETWORK))
    constructor(searchApi: SearchGateway, apiKey: String) : this({query->searchApi.search(apiKey,query)})
    override val spec = ToolSpec(
        name = "web_search",
        description = ModelText.text("tool/web_search/description"),
        parameterName = "query",
        parameterDescription = "搜索关键词，1 到 128 个字符"
    )

    override fun describe(argumentsJson: String): String =
        "搜索：" + JSONObject(argumentsJson).stringOrNull("query").orEmpty().trim()

    override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
    override fun executeWithOutcome(argumentsJson: String): com.mindtravel.reduction.runtime.loading.tool.ToolExecution {
        val query = JSONObject(argumentsJson).stringOrNull("query")?.trim().orEmpty()
        require(query.isNotBlank()) { "query 为空" }
        val results = search(query)
        if (results.isEmpty()) return com.mindtravel.reduction.runtime.loading.tool.ToolExecution("没有找到相关结果", errorCode = "no_results")
        val text = buildString {
            appendLine("网页搜索摘要")
            results.forEachIndexed { index, item ->
                appendLine("${index + 1}. ${item.title}")
                appendLine(item.url)
                appendLine(item.summary)
                appendLine(if (item.content.isBlank()) "（没有读到正文）" else "正文：\n" + item.content)
                appendLine()
            }
        }.trimEnd()
        return com.mindtravel.reduction.runtime.loading.tool.ToolExecution(text, receipts = results.map { com.mindtravel.reduction.runtime.loading.tool.ToolReceipt("search",it.url) })
    }
}

/** A declaration and its admission check must refer to the same saved binding. */
data class BoundWorkspaceSearchTool(
    override val tool: WebSearchTool,
    override val origin: String,
    override val available: () -> Boolean,
) : WorkspaceSearchBinding
