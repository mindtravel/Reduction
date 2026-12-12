package com.mindtravel.reduction.plugin.tool.email

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards

/** Registers the email interface with any host that offers saved settings and its program cards. */
class EmailPlugin : ToolPlugin {
    override val id = "email"
    override val tools = listOf("email")

    override fun tools(context: PluginContext): List<ChatTool> {
        val config = context.find(IntegrationConfig::class.java) ?: return emptyList()
        val cards = context.find(ProgramCards::class.java) ?: return emptyList()
        return listOf(EmailTool(config, cards))
    }
}
