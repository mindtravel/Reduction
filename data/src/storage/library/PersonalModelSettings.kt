package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.data.sync.ModelSettingsSync
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.runtime.api.io.RetiredNames
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/** Implemented by the host's existing at-rest settings cipher. Never a pairing or CLI-login key. */
interface PersonalModelSettingsCipher {
    fun seal(value: String): String
    fun open(value: String): String
}

class ModelSettingsException(val code: String, message: String) : IllegalStateException(message)

/** Safe for status/UI diagnostics: no provider addresses, keys or options. Empty revision cannot authorize a write. */
data class ModelSettingsStatus(
    val role: String, val configured: Boolean, val revision: String, val syncState: String,
    val confirmationState: String, val confirmedPeers: Set<String>, val pendingPeers: Set<String>,
    val conflictIds: List<String>, val code: String? = null
) {
    fun toJson() = JSONObject().put("role", role).put("configured", configured).put("revision", revision)
        .put("syncState", syncState).put("confirmationState", confirmationState)
        .put("confirmedPeers", JSONArray(confirmedPeers.sorted())).put("pendingPeers", JSONArray(pendingPeers.sorted()))
        .put("conflictIds", JSONArray(conflictIds)).put("code", code ?: JSONObject.NULL)
}

/** Configuration requires explicit access; default diagnostic rendering stays redacted. */
class ModelSettingsConflict internal constructor(val id: String, val role: String, private val value: String) {
    fun configuration() = JSONObject(value)
    override fun toString() = "ModelSettingsConflict(id=$id, role=$role, configuration=redacted)"
}

/** Three separately merged, encrypted role configurations. Ordinary personal snapshots exclude this data. */
class PersonalModelSettings internal constructor(
    private val transaction: PersonalTransaction,
    private val cipher: () -> PersonalModelSettingsCipher?
) {
    private var cachedState: ModelSettingsState? = null
    private var cacheLoaded = false
    private inline fun <T> mutation(work: () -> T): T = try { work() } catch (failure: Throwable) {
        transaction.rollbackOnly = true
        throw failure
    }
    fun read(role: String): JSONObject? {
        requireRole(role)
        return state().roles[role]?.let(::JSONObject)
    }

    /** Use for migration or an already checked save inside this same personal transaction. */
    fun write(role: String, value: JSONObject) = writeChecked(role, value, null)
    /** The token includes the full role and its conflicts; another role's edits do not invalidate it. */
    fun write(role: String, value: JSONObject, expectedRevision: String) = writeChecked(role, value, expectedRevision)

    private fun writeChecked(role: String, value: JSONObject, expectedRevision: String?) = mutation {
        requireRole(role)
        val current = state()
        if (expectedRevision != null && current.revision(role) != expectedRevision)
            throw ModelSettingsException("revision_conflict", "模型配置已变化，请重新读取")
        install(current.copy(roles = current.roles + (role to modelJson(value))))
        Unit
    }

    fun conflicts(role: String): List<ModelSettingsConflict> {
        requireRole(role)
        return state().conflicts.entries.filter { it.value.role == role }.sortedBy { it.key }.map {
            ModelSettingsConflict(it.key, role, it.value.value)
        }
    }

    fun status(role: String): ModelSettingsStatus {
        requireRole(role)
        return try { availableStatus(role) } catch (failure: ModelSettingsException) {
            ModelSettingsStatus(role, false, "", "unavailable", "unavailable", emptySet(), emptySet(), emptyList(), failure.code)
        }
    }

    private fun availableStatus(role: String): ModelSettingsStatus {
        if (cipher() == null) throw ModelSettingsException("cipher_unavailable", "共享模型设置需要本机密码器")
        val current = state()
        val revision = current.revision(role)
        fun confirmed(key: String): Boolean = try {
            transaction.meta(key)?.let { ModelSettingsSync.baseline(JSONObject(it))[role] == revision } ?: false
        } catch (_: Exception) { throw ModelSettingsException("sync_receipt_invalid", "模型同步回执格式无效") }
        val peers = linkedMapOf<String, Boolean>()
        if (transaction.meta("seal.desktopLibrary") != null) peers["desktop"] = confirmed(ModelSettingsSync.BASELINE)
        if (transaction.meta("seal.phone") != null) peers["phone"] = confirmed(ModelSettingsSync.LAST_PHONE)
        val confirmation = when {
            peers.isEmpty() -> "local"
            peers.values.all { it } -> "synced"
            else -> "pending"
        }
        val conflicts = current.conflicts.filterValues { it.role == role }.keys.sorted()
        return ModelSettingsStatus(role, role in current.roles, revision, if (conflicts.isEmpty()) confirmation else "conflict",
            confirmation, peers.filterValues { it }.keys, peers.filterValues { !it }.keys, conflicts)
    }

    /** Null candidate keeps the current complete role. Only candidates in the checked revision are resolved. */
    fun resolve(role: String, candidateId: String?, expectedRevision: String): ModelSettingsStatus = mutation {
        requireRole(role)
        val current = state()
        if (current.revision(role) != expectedRevision)
            throw ModelSettingsException("revision_conflict", "模型冲突已变化，请重新读取")
        val value = if (candidateId == null) current.roles[role]
            ?: throw ModelSettingsException("not_configured", "当前模型配置不存在") else {
            val candidate = current.conflicts[candidateId]?.takeIf { it.role == role }
                ?: throw ModelSettingsException("candidate_unavailable", "模型冲突候选已变化，请重新读取")
            candidate.value
        }
        val resolved = current.conflicts.filterValues { it.role == role }.keys.associateWith { role }
        install(current.copy(roles = current.roles + (role to value),
            conflicts = current.conflicts.filterKeys { it !in resolved }, resolved = current.resolved + resolved))
        status(role)
    }

    internal fun forSync(): ModelSettingsState? {
        if (cipher() == null) {
            if (transaction.meta(RECORD) != null)
                throw ModelSettingsException("cipher_unavailable", "共享模型设置需要本机密码器")
            return null
        }
        return state()
    }

    internal fun state(): ModelSettingsState {
        if (cacheLoaded) return requireNotNull(cachedState)
        val raw = transaction.meta(RECORD) ?: return ModelSettingsState().also { cachedState = it; cacheLoaded = true }
        val codec = cipher() ?: throw ModelSettingsException("cipher_unavailable", "共享模型设置需要本机密码器")
        return try {
            ModelSettingsState.decode(JSONObject(codec.open(raw))).also { cachedState = it; cacheLoaded = true }
        } catch (_: Exception) {
            throw ModelSettingsException("stored_configuration_unavailable", "共享模型设置无法解密或格式无效；原记录已保留")
        }
    }

    internal fun install(value: ModelSettingsState): Boolean = mutation {
        val codec = cipher() ?: throw ModelSettingsException("cipher_unavailable", "共享模型设置需要本机密码器")
        if (state() == value) return@mutation false
        val encrypted = try { codec.seal(value.encode().toString()) }
            catch (_: Exception) { throw ModelSettingsException("encryption_failed", "共享模型设置加密失败；原记录已保留") }
        try { transaction.setMeta(RECORD, encrypted) }
        catch (_: Exception) { throw ModelSettingsException("storage_failed", "共享模型设置提交失败；原记录已保留") }
        cachedState = value; cacheLoaded = true
        transaction.changed = true
        true
    }

    companion object {
        const val RECORD = "settings.shared-models.v1"
        internal val ROLES = setOf("assistant", "orchestrator", "worker")
        // Shared with the phone, which keeps writing the pre-migration spelling until its own cleanup.
        // The desktop opening migration rewrites those keys before any desktop read.
        private val LEGACY_ROLES = RetiredNames.of("role").keys
        internal val READABLE_ROLES = ROLES + LEGACY_ROLES
        internal fun requireRole(role: String) = require(role in READABLE_ROLES) { "无效的共享模型角色" }
    }
}

/** Content equality excludes random ciphertext. Neither debug rendering nor exceptions print credential values. */
internal data class ModelSettingsCandidate(val role: String, val value: String) {
    override fun toString() = "ModelSettingsCandidate(redacted)"
}
internal data class ModelSettingsState(
    val roles: Map<String, String> = emptyMap(),
    val conflicts: Map<String, ModelSettingsCandidate> = emptyMap(),
    val resolved: Map<String, String> = emptyMap()
) {
    override fun toString() = "ModelSettingsState(redacted)"
    fun encode(): JSONObject = JSONObject().put("version", 2)
        .put("roles", JSONObject().apply { roles.forEach { (role, value) -> put(role, JSONObject(value)) } })
        .put("conflicts", JSONObject().apply {
            conflicts.forEach { (id, candidate) -> put(id, JSONObject().put("role", candidate.role).put("value", JSONObject(candidate.value))) }
        }).put("resolved", JSONObject(resolved))
    fun revision(role: String): String = modelHash(modelJson(JSONObject()
        .put("value", roles[role]?.let(::JSONObject) ?: JSONObject.NULL)
        .put("conflicts", JSONObject().apply {
            conflicts.filterValues { it.role == role }.forEach { (id, value) -> put(id, JSONObject(value.value)) }
        }).put("resolved", JSONArray(resolved.filterValues { it == role }.keys.sorted()))))
    fun baseline(): JSONObject = JSONObject().apply {
        (PersonalModelSettings.ROLES + roles.keys).forEach { put(it, revision(it)) }
    }

    companion object {
        fun decode(json: JSONObject): ModelSettingsState = try {
            val version = json.get("version")
            require(version == 1 || version == 2)
            if (version == 1) PersonalWire.fields(json, "version", "roles", "conflicts")
            else PersonalWire.fields(json, "version", "roles", "conflicts", "resolved")
            val rawRoles = json.getJSONObject("roles")
            val roles = rawRoles.keys().asSequence().associateWith { role ->
                PersonalModelSettings.requireRole(role)
                modelJson(rawRoles.getJSONObject(role))
            }
            val rawConflicts = json.getJSONObject("conflicts")
            val conflicts = rawConflicts.keys().asSequence().associateWith { id ->
                BlobHash(id)
                val entry = rawConflicts.getJSONObject(id)
                PersonalWire.fields(entry, "role", "value")
                val role = entry.get("role") as String
                PersonalModelSettings.requireRole(role)
                ModelSettingsCandidate(role, modelJson(entry.getJSONObject("value")))
            }
            val rawResolved = if (version == 1) JSONObject() else json.getJSONObject("resolved")
            val resolved = rawResolved.keys().asSequence().associateWith { id ->
                BlobHash(id)
                require(id !in conflicts)
                (rawResolved.get(id) as String).also(PersonalModelSettings::requireRole)
            }
            ModelSettingsState(roles, conflicts, resolved)
        } catch (_: Exception) { throw IllegalArgumentException("共享模型配置格式无效") }
    }
}
internal fun newModelConflictId() = BlobHash.of(java.util.UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII)).value
internal fun modelHash(value: String) = BlobHash.of(value.toByteArray(Charsets.UTF_8)).value

/** Object order, platform JSON escaping and numeric formatting do not create fictitious edits. */
internal fun modelJson(value: JSONObject): String {
    // Android and JSON-java choose different optional slash escapes. Identity must not depend on that choice.
    fun quote(value: String) = buildString {
        append('"')
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            else -> if (c.code < 32 || c.isSurrogate()) append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
        }
        append('"')
    }
    fun render(item: Any?): String = when (item) {
        null, JSONObject.NULL -> "null"
        is String -> quote(item)
        is Boolean -> item.toString()
        is Number -> BigDecimal(item.toString()).stripTrailingZeros().toPlainString()
        is JSONArray -> (0 until item.length()).joinToString(",", "[", "]") { render(item.get(it)) }
        is JSONObject -> item.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            quote(it) + ":" + render(item.get(it))
        }
        else -> throw IllegalArgumentException("共享模型配置值无效")
    }
    return try { render(value) } catch (_: Exception) { throw IllegalArgumentException("共享模型配置值无效") }
}
