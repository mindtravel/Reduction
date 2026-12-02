package com.mindtravel.reduction.plugin.model.chatgptdot

import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelPlugin
import com.mindtravel.reduction.runtime.model.ModelTransports
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext

/** GPT-Dot: the Responses wire extended with tool leases, reached through the host's Dot connection. */
class ChatGptDotPlugin : ModelPlugin {
    override val id = "chatgpt-dot"
    override val providers = setOf("gpt-dot")
    override val hostInstructions: String get() = GptDotHostPermissions.instructions

    override fun gateway(provider: String, context: PluginContext): ChatGateway? {
        val transports = context.find(ModelTransports::class.java) ?: return null
        return transports.dot?.let { GptDotGateway(it, transports.dotStream) }
    }
}
