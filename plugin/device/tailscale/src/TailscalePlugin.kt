package com.mindtravel.reduction.plugin.device.tailscale

import com.mindtravel.reduction.runtime.loading.plugin.DeviceTransportEndpoint
import com.mindtravel.reduction.runtime.loading.plugin.DeviceTransportPlugin
import com.mindtravel.reduction.runtime.loading.plugin.DeviceTransportState
import com.mindtravel.reduction.runtime.loading.plugin.DeviceTransportStatus
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import java.io.File

class TailscalePlugin : DeviceTransportPlugin {
    override val id = "tailscale"
    override val capabilities = setOf("device:tailscale", "transport:tailscale")
    override val tools = listOf("tailscale_status", "tailscale_config_read", "tailscale_config_write")
    override val defaultEnabled = false

    private val configStore = TailscaleConfigStore(
        File(System.getenv("REDUCTION_TAILSCALE_CONFIG")?.takeIf(String::isNotBlank)
            ?: System.getProperty("user.home") + "/.config/reduction/tailscale.json")
    )

    override fun tools(context: PluginContext): List<ChatTool> = TailscaleTools(configStore = configStore).tools

    override fun transport(context: PluginContext) = object : com.mindtravel.reduction.runtime.loading.plugin.DeviceTransport {
        override fun status(): DeviceTransportStatus {
            val config = runCatching { configStore.read() }.getOrNull()
                ?: return DeviceTransportStatus(DeviceTransportState.AUTH_REQUIRED, "尚未配置 Tailscale SSH 路由")
            return DeviceTransportStatus(DeviceTransportState.READY, "本机配置已就绪")
        }

        override fun endpoint(): DeviceTransportEndpoint? {
            val config = runCatching { configStore.read() }.getOrNull() ?: return null
            return DeviceTransportEndpoint(config.host, config.port, config.user, config.hostKey)
        }
    }
}
