package com.mindtravel.reduction.plugin.tool.zhihu

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards

/** Registers the public Zhihu reader with any host that offers saved settings and its program cards. */
class ZhihuPlugin : ToolPlugin {
    override val id = "zhihu"
    override val tools = listOf("zhihu", "zhihu_cli")

    override fun tools(context: PluginContext): List<ChatTool> {
        val config = context.find(IntegrationConfig::class.java) ?: return emptyList()
        val cards = context.find(ProgramCards::class.java) ?: return emptyList()
        return listOf(ZhihuTool(config, cards))
    }
}
