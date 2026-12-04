package com.mindtravel.reduction.plugin.tool.calculator

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** Registers the calculator with any host that loads plugins. */
class CalculatorPlugin : ToolPlugin {
    override val id = "calculator"
    override val tools = listOf("calculator")
    override fun tools(context: PluginContext): List<ChatTool> = listOf(CalculatorTool())
}
