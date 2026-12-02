/* Port of pinned SuperAgent Store.settings/saveSettings and Versions. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import java.time.Instant

data class SettingsSaveRecord(val source: String = "internal", val policyVersion: String = "",
    val policyChanged: Boolean = false, val notified: List<String> = emptyList(), val block: String? = null)
data class SettingsVersion(val revision: Long, val savedAt: String, val source: String, val block: String?,
    val policyVersion: String, val policyChanged: Boolean, val notified: List<String>, val settings: SuperAgentSettings)

/** Keeps the original wire schema; ordered JSON is needed for the upstream policy hash. */
internal class StoreSettings(private val store: Store) {
    fun current(): SuperAgentSettings {
        val revision = (store.get("settings-revision") as? Number)?.toLong() ?: return SuperAgentSettings.parse("{}")
        return version(revision)?.settings ?: SuperAgentSettings.parse("{}")
    }
    fun blockRevision(block: String): Long = (store.get("settings-block-revision:$block") as? Number)?.toLong() ?: 0
    fun save(value: SuperAgentSettings, record: SettingsSaveRecord): SuperAgentSettings {
        val settings = SuperAgentSettings.parse(value.encode())
        return store.atomic {
            val revision = ((store.get("settings-revision") as? Number)?.toLong() ?: 0) + 1
            val saved = linkedMapOf<String,Any?>("source" to record.source).apply {
                if (record.block != null) put("block",record.block)
                put("policyVersion",record.policyVersion);put("policyChanged",record.policyChanged);put("notified",record.notified)
                put("revision",revision);put("savedAt",instantTime(Instant.now()));put("settings",settings.toValue())
            }
            store.sql { it.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                "settings-version:$revision",PolicyJson.stringify(saved)) }
            store.set("settings-revision",revision)
            record.block?.let { store.set("settings-block-revision:$it",blockRevision(it)+1) }
            settings
        }
    }
    fun history(limit: Int): List<SettingsVersion> {
        require(limit >= 0)
        return store.keys("settings-version:").mapNotNull { name ->
            name.removePrefix("settings-version:").toLongOrNull()?.let(::version)
        }.sortedByDescending { it.revision }.take(limit)
    }
    private fun version(revision: Long): SettingsVersion? = store.readSql { sql ->
        val raw = sql.query("SELECT value FROM kv WHERE key=?","settings-version:$revision").singleOrNull()?.text(0) ?: return@readSql null
        val value = PolicyJson.parse(raw) as Map<*,*>
        SettingsVersion((value["revision"] as Number).toLong(),value["savedAt"] as String,
            value["source"] as String,value["block"] as? String,value["policyVersion"] as String,
            value["policyChanged"] as Boolean,(value["notified"] as List<*>).map { it as String },
            SuperAgentSettings.fromValue(value["settings"]))
    }
}
