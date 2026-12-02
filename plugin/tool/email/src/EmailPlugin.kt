package com.mindtravel.reduction.plugin.tool.email

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** An intentionally empty placeholder for the not-yet-implemented email tools. */
class EmailPlugin : ToolPlugin {
    override val id = "email"
    override fun tools(context: PluginContext): List<ChatTool> = emptyList()
}
