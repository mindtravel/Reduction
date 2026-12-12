package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import org.json.JSONObject
import java.io.File

/** Only the language and color theme travel. Each setting carries its own change time. */
class AppearancePreferences(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private var values = readValues()
    var onChange: () -> Unit = {}

    private fun readValues(): JSONObject {
        val entries = preferences.readEntries(file)
        return JSONObject().also { value -> entries.forEach { (key, entry) -> value.put(key, entry) } }
    }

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
        preferences.save(file, next.keys().asSequence().associateWith { key -> next.getJSONObject(key) })
        values = next
        onChange()
        return true
    }

    companion object {
        val fields: Set<String> = setOf("language", "skin")
        private val skinId = Regex("[a-z][a-z0-9_-]{0,39}")

        private val preferences = EntryFile<JSONObject>(
            name = "appearance.json",
            writes = 1,
            reads = 1..1,
            parse = { key, value ->
                val entry = value as? JSONObject ?: throw IllegalArgumentException("不是条目对象")
                require(entry.keySet() == setOf("value", "at")) { "条目字段不匹配" }
                val text = entry.opt("value") as? String ?: throw IllegalArgumentException("缺少字符串值")
                val at = entry.opt("at") as? Number ?: throw IllegalArgumentException("缺少时间")
                require(at.toLong() in 1 until Long.MAX_VALUE) { "时间无效" }
                require(validValue(key, text)) { "值无效" }
                entry
            },
            render = { it },
            onUnreadableSave = SavePolicy.BackupThenOverwrite,
            report = { System.err.println(it) }
        )

        fun validValue(key: String, value: String): Boolean = when (key) {
            "skin" -> skinId.matches(value)
            "language" -> value == "zh" || value == "en"
            else -> false
        }
    }
}
