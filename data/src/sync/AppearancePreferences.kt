package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.runtime.api.io.installFrom
import org.json.JSONObject
import java.io.File

/** Only the language and color theme travel. Each setting carries its own change time. */
class AppearancePreferences(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private var values = if (file.isFile) JSONObject(file.readText()) else JSONObject()
    var onChange: () -> Unit = {}

    @Synchronized fun export() = JSONObject(values.toString())

    @Synchronized fun set(key: String, value: String, seed: Boolean = false): Boolean {
        require(validValue(key, value))
        val old = values.optJSONObject(key)
        if ((seed && old != null) || old?.optString("value") == value) return false
        // Imported browser preferences predate explicitly saved cross-device choices.
        val at = if (seed) 1L else maxOf(now(), (old?.getLong("at") ?: 0L) + 1)
        return merge(JSONObject().put(key, JSONObject().put("value", value).put("at", at)))
    }

    @Synchronized fun merge(remote: JSONObject): Boolean {
        val next = export()
        var changed = false
        for (key in fields) {
            val entry = remote.optJSONObject(key) ?: continue
            val value = entry.optString("value")
            val at = entry.optLong("at", 0)
            if (!validValue(key, value) || at !in 1 until Long.MAX_VALUE) continue
            val old = values.optJSONObject(key)
            val previous = old?.optLong("at") ?: 0L
            // A deterministic tie-break also converges after simultaneous offline changes.
            if (at < previous || (at == previous && value <= old?.optString("value").orEmpty())) continue
            next.put(key, JSONObject().put("value",value).put("at",at))
            changed = true
        }
        if (!changed) return false
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(next.toString())
        file.installFrom(tmp)
        values = next
        onChange()
        return true
    }

    companion object {
        val fields: Set<String> = setOf("language", "skin")
        private val skinId = Regex("[a-z][a-z0-9_-]{0,39}")

        fun validValue(key: String, value: String): Boolean = when (key) {
            "skin" -> skinId.matches(value)
            "language" -> value == "zh" || value == "en"
            else -> false
        }
    }
}
