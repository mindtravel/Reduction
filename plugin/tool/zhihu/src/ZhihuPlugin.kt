package com.mindtravel.reduction.plugin.tool.zhihu

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** An intentionally empty placeholder for the not-yet-implemented Zhihu tools. */
class ZhihuPlugin : ToolPlugin {
    override val id = "zhihu"
    override fun tools(context: PluginContext): List<ChatTool> = emptyList()
}
