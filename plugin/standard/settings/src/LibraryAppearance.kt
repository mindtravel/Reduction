package com.mindtravel.reduction.settings.storage

import com.mindtravel.reduction.personal.PersonalStore
import org.json.JSONObject

class LibraryAppearance(private val store: PersonalStore) {
    var onChange: () -> Unit = {}

    fun export(): JSONObject {
        val preferences = store.preferences()
        return JSONObject().apply {
            preferences.language?.let { put("language", JSONObject().put("value", it)) }
            preferences.skin?.let { put("skin", JSONObject().put("value", it)) }
        }
    }

    fun set(key: String, value: String): Boolean {
        val changed = store.transaction {
            val old = preferences()
            val next = when (key) {
                "language" -> old.copy(language = value)
                "skin" -> old.copy(skin = value)
                else -> throw IllegalArgumentException("未知的外观设置")
            }
            if (old == next) return@transaction false
            setPreferences(next)
            true
        }
        if (changed) runCatching(onChange).onFailure {
            com.mindtravel.reduction.diagnostics.Logs.add("Appearance saved; notification failed: ${it.javaClass.simpleName}")
        }
        return true
    }
}
