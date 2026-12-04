package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.platform.MicrophoneInput

import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure

import com.mindtravel.reduction.runtime.api.io.installFrom
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** The chosen input belongs to this Windows installation, outside the shared library. */
class WindowsMicrophones(
    private val preference: File,
    private val available: () -> List<WindowsPcm.Input> = WindowsPcm::inputs
) : MicrophoneInput {
    companion object {
        const val SYSTEM = "system"
        private val inputId = Regex("mic-[a-f0-9]{64}")
    }

    @Synchronized
    override fun settings(change: JSONObject): JSONObject {
        require(change.length() == 0 || change.keySet() == setOf("id"))
        val devices = available()
        val id = if (change.has("id")) {
            change.getString("id").also { choice ->
                require(choice == SYSTEM || inputId.matches(choice))
                if (choice != SYSTEM && devices.none { it.id == choice }) {
                    throw CaptureFailure("MicrophoneDisconnected")
                }
                val parent = preference.absoluteFile.parentFile.toPath()
                Files.createDirectories(parent)
                val next = Files.createTempFile(parent, ".microphone-", ".tmp").toFile()
                try {
                    next.writeText(choice, Charsets.UTF_8)
                    preference.installFrom(next)
                } finally {
                    next.delete()
                }
            }
        } else selected()
        return JSONObject().put("selected", id).put("devices", JSONArray(
            (listOf(WindowsPcm.Input(SYSTEM, "系统默认")) + devices).map { device ->
                JSONObject().put("id", device.id).put("name", device.name)
            }))
    }

    @Synchronized
    override fun captureInput(): String? {
        val id = selected()
        if (id == SYSTEM) return null
        if (available().none { it.id == id }) throw CaptureFailure("MicrophoneDisconnected")
        return id
    }

    private fun selected(): String {
        if (!preference.exists()) return SYSTEM
        val id = preference.readText(Charsets.UTF_8).trim()
        check(id == SYSTEM || inputId.matches(id)) { "Invalid Windows microphone preference" }
        return id
    }
}
