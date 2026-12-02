package com.mindtravel.reduction.plugin.tool.wechat

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** An intentionally empty placeholder for the not-yet-implemented WeChat tools. */
class WeChatPlugin : ToolPlugin {
    override val id = "wechat"
    override fun tools(context: PluginContext): List<ChatTool> = emptyList()
}
