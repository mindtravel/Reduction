package com.mindtravel.reduction.plugin.tool.search

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.SearchToolService

/** Registers web search when the host supplies a search already bound to its provider and credential. */
class SearchPlugin : ToolPlugin {
    override val id = "search"
    override val tools = listOf("web_search")

    override fun tools(context: PluginContext): List<ChatTool> {
        val service = context.find(SearchToolService::class.java) ?: return emptyList()
        return listOf(WebSearchTool { service.search(it) })
    }
}
