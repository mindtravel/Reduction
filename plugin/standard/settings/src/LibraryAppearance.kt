package com.mindtravel.reduction.plugin.standard.settings

import com.mindtravel.reduction.data.storage.library.PersonalStore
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
                "skin" -> old.copy(skin = STORED_SKIN_IDS[value] ?: value)
                else -> throw IllegalArgumentException("未知的外观设置")
            }
            if (old == next) return@transaction false
            setPreferences(next)
            true
        }
        if (changed) runCatching(onChange).onFailure {
            com.mindtravel.reduction.logging.diagnostics.Logs.add("Appearance saved; notification failed: ${it.javaClass.simpleName}")
        }
        return true
    }

    private companion object {
        /**
         * The library keeps the identifiers every released version can read. Versions before the
         * 2026-12 rename reject an underscore in a skin id, and the same library is shared with
         * them through sync and through reinstalling an older build. InstalledSkins maps these
         * back to the current names when reading.
         */
        val STORED_SKIN_IDS = mapOf(
            "handwritten_letter" to "letter-paper",
            "black_minimal" to "classic",
            "white_minimal" to "minimal",
        )
    }
}
