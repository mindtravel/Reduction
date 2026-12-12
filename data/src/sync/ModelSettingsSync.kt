package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.ModelSettingsCandidate
import com.mindtravel.reduction.data.storage.library.ModelSettingsState
import com.mindtravel.reduction.data.storage.library.PersonalModelSettings
import com.mindtravel.reduction.data.storage.library.newModelConflictId
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONObject

/** Only the authenticated exchange calls this; provider JSON never enters PersonalSnapshot or public exports. */
internal object ModelSettingsSync {
    const val BASELINE = "sync.models.baseline"
    const val LAST_PHONE = "sync.models.lastPhone"

    fun baseline(raw: JSONObject): Map<String, String> = try {
        raw.keys().asSequence().associateWith { role ->
            PersonalModelSettings.requireRole(role)
            BlobHash(raw.get(role) as String).value
        }
    } catch (_: Exception) {
        throw IllegalArgumentException("共享模型同步基线无效")
    }

    fun merge(base: Map<String, String>, primary: ModelSettingsState, other: ModelSettingsState): ModelSettingsState {
        require(primary.conflicts.keys.intersect(other.conflicts.keys).all { primary.conflicts[it] == other.conflicts[it] }) {
            "模型冲突身份对应不同配置"
        }
        require(primary.resolved.keys.intersect(other.resolved.keys).all { primary.resolved[it] == other.resolved[it] }) {
            "模型冲突解决身份不一致"
        }
        val resolved = other.resolved + primary.resolved
        val allConflicts = other.conflicts + primary.conflicts
        require(allConflicts.keys.intersect(resolved.keys).all { allConflicts.getValue(it).role == resolved[it] }) {
            "模型冲突解决不属于此角色"
        }
        val conflicts = allConflicts.filterKeys { it !in resolved }.toMutableMap()
        val roles = (primary.roles.keys + other.roles.keys).associateWith { role ->
            val a = primary.roles[role]
            val b = other.roles[role]
            when {
                a == null -> requireNotNull(b)
                b == null || a == b -> a
                primary.revision(role) == base[role] -> b
                other.revision(role) == base[role] -> a
                else -> {
                    // Retain the alternative as a complete role, never combine endpoint/key/options fields.
                    if (conflicts.values.none { it.role == role && it.value == b })
                        conflicts[newModelConflictId()] = ModelSettingsCandidate(role, b)
                    a
                }
            }
        }
        return ModelSettingsState(roles, conflicts, resolved)
    }
}
