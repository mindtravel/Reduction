package com.mindtravel.reduction.core.settings

import org.json.JSONArray
import org.json.JSONObject

/** Apply edits from an open form to the current settings. A conflicting credential or workspace grant needs a fresh form. */
class SettingsEdit private constructor(val proposed: AppSettings, private val original: AppSettings) {
    fun resolve(current: AppSettings): AppSettings {
        if (original == current) return proposed
        fun same(a: Any?, b: Any?): Boolean = when {
            a is JSONObject && b is JSONObject -> {
                val keys = a.keys().asSequence().toSet()
                keys == b.keys().asSequence().toSet() && keys.all { same(a.get(it), b.get(it)) }
            }
            a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.get(it), b.get(it)) }
            else -> a == b
        }
        fun merge(key: String, base: Any?, edit: Any?, live: Any?): Any? = when {
            same(edit,base) -> live
            same(live,base) || same(edit,live) -> edit
            key == "promptLibrary" -> current.promptLibrary.mergeVersions(proposed.promptLibrary,
                original.promptLibrary.assistantId != proposed.promptLibrary.assistantId).toJson()
            base is JSONObject && edit is JSONObject && live is JSONObject && !base.has("baseUrl") -> JSONObject().apply {
                for (field in (base.keys().asSequence() + edit.keys().asSequence() + live.keys().asSequence()).toSet()) {
                    put(field, merge(field, base.opt(field), edit.opt(field), live.opt(field)))
                }
            }
            else -> error("设置已在其他设备或窗口修改，请重新打开后保存")
        }
        return AppSettings.fromJson(merge("", original.toJson(), proposed.toJson(), current.toJson()).toString())
    }

    companion object {
        fun between(original: AppSettings, proposed: AppSettings) = SettingsEdit(proposed, original)
        private fun readForm(form: JSONObject): AppSettings {
            // Paired availability is a read-only host observation. Only the host can grant it.
            form.remove("pairedApi")
            return AppSettings.fromJson(form.toString())
        }

        fun read(raw: String): SettingsEdit {
            val input = JSONObject(raw)
            require(input.keys().asSequence().toSet() == setOf("original","settings"))
            return SettingsEdit(readForm(input.getJSONObject("settings")), readForm(input.getJSONObject("original")))
        }
    }
}
