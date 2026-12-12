package com.mindtravel.reduction.plugin.device.mika

import com.mindtravel.reduction.runtime.loading.plugin.DevicePlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolEndpoint
import com.mindtravel.reduction.runtime.loading.tool.ToolEndpointSource

/** The paired Android phone: four tools that drive the official Mika CLI. */
class MikaPlugin : DevicePlugin {
    override val id = "mika-phone"
    override val capabilities = setOf("phone-control")
    override val tools = listOf("mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel")
    override val defaultEnabled = false

    override fun repeatable(tool: String) = tool == "mika_phone_status"

    override fun tools(context: PluginContext): List<ChatTool> {
        val endpoint = context.find(ToolEndpointSource::class.java)
        return MikaPhoneTools { endpoint?.read() ?: ToolEndpoint("", "") }.tools()
    }
}
