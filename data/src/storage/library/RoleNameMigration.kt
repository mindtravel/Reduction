package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.runtime.api.io.RetiredNames
import org.json.JSONObject

/** Evidence returned after the desktop opening migration. [applied] is false on an already migrated library. */
data class RoleNameMigrationReceipt(val version: Int, val rewritten: Int, val applied: Boolean)

/**
 * One-time rewrite of the pre-orchestrator role vocabulary in a desktop library. Runtime
 * compatibility readers (PersonalModelSettings and PersonalTypes) also accept the old names;
 * everything else reads and writes `assistant / orchestrator / worker` only.
 */
object RoleNameMigration {
    const val MARKER = "schema.role-names"
    const val VERSION = 2
    private const val DEVICE = "settings.device.v1"
    private const val DEVICE_BACKUP = "settings.migration.device-models.v1"
    private const val LEGACY_CHOICES = "settings.device.chief-choices.v1"
    private const val CHOICES = "settings.device.orchestrator-choices.v1"
    private const val SHARED_MODELS = PersonalModelSettings.RECORD

    private val roles = RetiredNames.of("role")
    private val portablePrefixes = roles.map { (old, new) -> "model.$old." to "model.$new." }

    fun migrate(transaction: PersonalTransaction, open: (String) -> String, seal: (String) -> String): RoleNameMigrationReceipt {
        val installed = transaction.meta(MARKER)?.toIntOrNull() ?: 1
        if (installed >= VERSION) return RoleNameMigrationReceipt(VERSION, 0, false)
        var rewritten = 0

        val preferences = transaction.preferences()
        val portable = linkedMapOf<String, String>()
        for ((key, value) in preferences.portable) {
            val rename = portablePrefixes.singleOrNull { key.startsWith(it.first) }
            if (rename == null) portable[key] = value else {
                portable[rename.second + key.removePrefix(rename.first)] = value
                rewritten++
            }
        }
        if (portable != preferences.portable) transaction.setPreferences(preferences.copy(portable = portable))

        rewritten += rewriteCiphertext(transaction, DEVICE, open, seal) { json -> renameDevice(json) }
        rewritten += rewriteCiphertext(transaction, DEVICE_BACKUP, open, seal) { json -> renameDevice(json) }
        rewritten += rewriteCiphertext(transaction, SHARED_MODELS, open, seal) { json -> renameSharedModels(json) }

        transaction.meta(LEGACY_CHOICES)?.let { legacy ->
            if (transaction.meta(CHOICES) == null) transaction.setMeta(CHOICES, legacy)
            transaction.setMeta(LEGACY_CHOICES, null)
            rewritten++
        }

        transaction.setMeta(MARKER, VERSION.toString())
        return RoleNameMigrationReceipt(VERSION, rewritten, true)
    }

    private fun rewriteCiphertext(transaction: PersonalTransaction, key: String,
                                  open: (String) -> String, seal: (String) -> String,
                                  rewrite: (JSONObject) -> Int): Int {
        val encrypted = transaction.meta(key) ?: return 0
        val source = JSONObject(open(encrypted))
        val count = rewrite(source)
        if (count > 0) transaction.setMeta(key, seal(source.toString()))
        return count
    }

    private fun renameDevice(json: JSONObject): Int {
        val source = json.optJSONObject("roleModels") ?: return 0
        var count = 0
        for ((old, new) in roles) {
            if (!source.has(old)) continue
            val value = source.remove(old)
            if (!source.has(new)) source.put(new, value)
            count++
        }
        return count
    }

    private fun renameSharedModels(json: JSONObject): Int {
        var count = 0
        json.optJSONObject("roles")?.let { rows ->
            for ((old, new) in roles) {
                if (!rows.has(old)) continue
                val value = rows.remove(old)
                if (!rows.has(new)) rows.put(new, value)
                count++
            }
        }
        json.optJSONObject("conflicts")?.let { rows ->
            for (id in rows.keys().asSequence().toList()) {
                val row = rows.optJSONObject(id) ?: continue
                val new = roles[row.optString("role")] ?: continue
                row.put("role", new)
                count++
            }
        }
        json.optJSONObject("resolved")?.let { rows ->
            for (id in rows.keys().asSequence().toList()) {
                val old = rows.optString(id)
                val new = roles[old] ?: continue
                rows.put(id, new)
                count++
            }
        }
        return count
    }
}
