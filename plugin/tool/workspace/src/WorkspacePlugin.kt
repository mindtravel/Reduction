package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/**
 * These tools need per-work-order context (authorized directories, the shell runtime, and ticket
 * materials) that no runtime contract can supply through [PluginContext] yet, so this plugin does
 * not contribute tools by itself.
 */
class WorkspacePlugin : ToolPlugin {
    override val id = "workspace"

    override fun tools(context: PluginContext): List<ChatTool> = emptyList()
}
