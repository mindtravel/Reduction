package com.mindtravel.reduction.runtime.loading.plugin

/** A device plugin that can also supply a host-owned transport endpoint. */
interface DeviceTransportPlugin : DevicePlugin {
    /** Runtime state is owned by the host; plugins only expose this read path. */
    fun transport(context: PluginContext): DeviceTransport = throw PluginUnavailable("This device has no transport")
}

data class DeviceTransportEndpoint(
    val host: String,
    val port: Int,
    val user: String,
    val hostKey: String? = null,
) {
    init {
        require(host.isNotBlank() && host.length <= 253 && host.none(Char::isISOControl)) { "Invalid transport host" }
        require(port in 1..65535) { "Invalid transport port" }
        require(user.isNotBlank() && user.length <= 128 && user.none(Char::isISOControl)) { "Invalid transport user" }
        require(hostKey == null || hostKey.startsWith("SHA256:")) { "Invalid transport host key" }
    }
}

enum class DeviceTransportState { READY, UNAVAILABLE, AUTH_REQUIRED, OFFLINE }

data class DeviceTransportStatus(val state: DeviceTransportState, val detail: String? = null)

interface DeviceTransport {
    fun status(): DeviceTransportStatus
    fun endpoint(): DeviceTransportEndpoint?
    fun close() = Unit
}
