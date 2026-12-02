package com.mindtravel.reduction.plugin.tool.search

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

class SearchPlugin : ToolPlugin {
    override val id = "search"

    override fun tools(context: PluginContext): List<ChatTool> = emptyList()
}
