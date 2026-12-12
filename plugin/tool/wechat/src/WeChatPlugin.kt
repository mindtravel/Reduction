package com.mindtravel.reduction.plugin.tool.wechat

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards

/** Registers the WeChat notification interface with any host that offers saved settings and its program cards. */
class WeChatPlugin : ToolPlugin {
    override val id = "wechat"
    override val tools = listOf("wechat")

    override fun tools(context: PluginContext): List<ChatTool> {
        val config = context.find(IntegrationConfig::class.java) ?: return emptyList()
        val cards = context.find(ProgramCards::class.java) ?: return emptyList()
        return listOf(WeChatTool(config, cards))
    }
}
