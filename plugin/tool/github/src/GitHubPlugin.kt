package com.mindtravel.reduction.plugin.tool.github

import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** Registers the read-only public repository tool with any host that loads plugins. */
class GitHubPlugin : ToolPlugin {
    override val id = "github"
    override val tools = listOf("github_repository")
    override fun tools(context: PluginContext): List<ChatTool> = listOf(PublicRepositoryTool(context.cancellation))
}
