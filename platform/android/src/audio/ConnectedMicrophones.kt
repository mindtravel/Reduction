package com.mindtravel.reduction.platform.android.audio

import android.media.AudioDeviceInfo
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import java.security.MessageDigest
import java.util.UUID

/** Maps an Android audio port to a preference key without treating an ALSA port as hardware identity. */
internal class ConnectedMicrophones {
    data class Port(val id: Int, val type: Int, val address: String)

    private val temporaryKeys = mutableMapOf<Port, String>()

    @Synchronized
    fun <T> enumerate(devices: List<T>, describe: (T) -> Port): Map<String, T> {
        val ports = devices.map { device -> describe(device) to device }
        temporaryKeys.keys.retainAll(ports.mapTo(hashSetOf()) { (port, _) -> port })
        return ports.mapNotNull { (port, device) ->
            val key = persistentKey(port) ?: if (supportsPlugInMic(port.type)) {
                temporaryKeys.getOrPut(port) { TEMPORARY_PREFIX + UUID.randomUUID() }
            } else null
            key?.let { it to device }
        }.groupBy({ it.first }, { it.second }).mapNotNull { (key, same) ->
            same.singleOrNull()?.let { key to it }
        }.toMap()
    }

    @Synchronized
    fun forget(removedPortIds: Set<Int>) {
        temporaryKeys.keys.removeAll { it.id in removedPortIds }
    }

    /** Existing Bluetooth wake and conversation routes retain their own routing policy. */
    fun <T> pressToTalkDevice(route: PcmInput.Route, inputs: Map<String, T>, describe: (T) -> Port): String? =
        if (route == PcmInput.Route.BUILT_IN) {
            inputs.entries.singleOrNull { supportsPlugInMic(describe(it.value).type) }?.key
        } else null

    private fun persistentKey(port: Port): String? {
        val address = when {
            port.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in"
            supportsPlugInMic(port.type) -> return null
            port.address.isBlank() || port.address.startsWith("/dev/") || port.address.startsWith("card=") -> return null
            else -> port.address
        }
        val descriptor = listOf(port.type.toString(), address).joinToString("\u0000")
        return "mic-" + MessageDigest.getInstance("SHA-256").digest(descriptor.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun supportsPlugInMic(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> true
        else -> false
    }

    companion object {
        private const val TEMPORARY_PREFIX = "mic-live-"
        fun isTemporary(key: String): Boolean = key.startsWith(TEMPORARY_PREFIX)
    }
}
