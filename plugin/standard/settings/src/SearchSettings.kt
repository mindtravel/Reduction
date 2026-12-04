package com.mindtravel.reduction.plugin.standard.settings

import com.mindtravel.reduction.runtime.api.capability.CapabilityActor
import com.mindtravel.reduction.runtime.api.capability.CapabilityReason
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.search.SearchBinding
import com.mindtravel.reduction.runtime.api.search.SearchBindingVersion
import com.mindtravel.reduction.runtime.api.search.SearchCredentialRef
import com.mindtravel.reduction.runtime.api.search.SearchEndpointRef
import org.json.JSONArray
import org.json.JSONObject

/** Protected records live beside the device settings; a caller supplies only the host-owned cipher. */
interface ProtectedSearchStorage {
    fun <T> transaction(work: ProtectedSearchTransaction.() -> T): T
}

interface ProtectedSearchTransaction {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

/** The existing encrypted personal-library metadata is the protected device store for search. */
class PersonalSearchStorage(private val store: PersonalStore) : ProtectedSearchStorage {
    override fun <T> transaction(work: ProtectedSearchTransaction.() -> T): T = store.transaction {
        work(object : ProtectedSearchTransaction {
            override fun read(key: String): String? = meta(key)
            override fun write(key: String, value: String?) = setMeta(key, value)
        })
    }
}

class SearchSettingsException(val code: String, message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

data class SearchConfiguration(
    val version: Int = 1,
    val revision: Long,
    val hostId: String,
    val defaultBindingId: String?,
    val overrides: Map<CapabilityActor, String>,
    val bindings: List<SearchBinding>
) {
    fun bindingFor(actor: CapabilityActor): SearchBinding? {
        val id = overrides[actor] ?: defaultBindingId ?: return null
        return bindings.singleOrNull { it.id == id }
    }

    fun toSafeJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("revision", revision)
        .put("hostId", hostId)
        .put("defaultBindingId", defaultBindingId ?: JSONObject.NULL)
        .put("overrides", overrides.toJson())
        .put("bindings", JSONArray(bindings.sortedBy { it.id }.map { binding ->
            JSONObject().put("id", binding.id).put("enabled", binding.enabled)
                .put("providerId", binding.providerId)
                .put("endpointRef", JSONObject().put("hostId", binding.endpointRef.hostId).put("id", binding.endpointRef.id))
                .put("credentialRef", binding.credentialRef?.let {
                    JSONObject().put("hostId", it.hostId).put("id", it.id)
                } ?: JSONObject.NULL)
                .put("revision", binding.revision)
        }))
}

data class SearchCredentialMetadata(
    val ref: SearchCredentialRef,
    val providerId: String,
    val purpose: String,
    val endpointRef: SearchEndpointRef,
    val endpointRevision: Long,
    val revision: Long
) {
    fun toSafeJson(): JSONObject = JSONObject()
        .put("ref", JSONObject().put("hostId", ref.hostId).put("id", ref.id))
        .put("providerId", providerId)
        .put("purpose", purpose)
        .put("endpointRef", JSONObject().put("hostId", endpointRef.hostId).put("id", endpointRef.id))
        .put("endpointRevision", endpointRevision)
        .put("revision", revision)

    fun metaJson(): JSONObject = toSafeJson()
}

data class SearchCredentialRecord(
    val ref: SearchCredentialRef,
    val providerId: String,
    val purpose: String,
    val endpointRef: SearchEndpointRef,
    val endpointRevision: Long,
    val revision: Long,
    val secret: String
) {
    init {
        require(secret.isNotBlank()) { "搜索凭据为空" }
        require(purpose.isNotBlank()) { "搜索凭据用途为空" }
        require(revision >= 1) { "搜索凭据修订号无效" }
        require(endpointRevision >= 1) { "搜索凭据端点修订号无效" }
    }

    fun metadata() = SearchCredentialMetadata(ref, providerId, purpose, endpointRef, endpointRevision, revision)
}

data class SearchEndpointRecord(
    val ref: SearchEndpointRef,
    val providerId: String,
    val baseUrl: String,
    val revision: Long
) {
    init {
        require(baseUrl.isNotBlank()) { "搜索端点为空" }
        require(revision >= 1) { "搜索端点修订号无效" }
    }

    fun metadata() = SearchEndpointMetadata(ref, providerId, revision)
}

data class SearchEndpointMetadata(
    val ref: SearchEndpointRef,
    val providerId: String,
    val revision: Long
) {
    fun toSafeJson(): JSONObject = JSONObject()
        .put("ref", JSONObject().put("hostId", ref.hostId).put("id", ref.id))
        .put("providerId", providerId)
        .put("revision", revision)
}

data class SearchSettingsSnapshot(
    val hostId: String,
    val configuration: SearchConfiguration,
    val credentials: List<SearchCredentialMetadata>,
    val endpoints: List<SearchEndpointMetadata>
) {
    fun bindingFor(actor: CapabilityActor): SearchBinding? = configuration.bindingFor(actor)

    fun toSafeJson(): JSONObject = JSONObject()
        .put("hostId", hostId)
        .put("configuration", configuration.toSafeJson())
        .put("credentials", JSONArray(credentials.sortedBy { it.ref.id }.map { it.toSafeJson() }))
        .put("endpoints", JSONArray(endpoints.sortedBy { it.ref.id }.map { it.toSafeJson() }))
}

/** One atomic inspection and credential reveal at the local send boundary. */
data class SearchBindingInspection(
    val binding: SearchBinding?,
    val endpoint: SearchEndpointRecord?,
    val credential: SearchCredentialMetadata?,
    val version: SearchBindingVersion?,
    val reason: CapabilityReason
)

data class SearchStorageLease(
    val inspection: SearchBindingInspection,
    val secret: String?
)

/**
 * Versioned, host-scoped search configuration and protected credential/endpoint records.
 *
 * - The raw secret exists only in the sealed credential record and in [SearchStorageLease.secret]
 *   at the adapter send boundary; it never appears in a safe snapshot.
 * - Keeping a reference ID and binding revision unchanged while rotating a credential or endpoint
 *   changes the record revision, so an old handle fails its version check before any HTTP call.
 * - Changing an endpoint URL changes its revision; the old credential stays pinned to the old
 *   revision and is incompatible until the user explicitly re-authorises it.
 * - No voice, Orchestrator or Worker model key is read or migrated here.
 */
class SearchSettings(
    private val storage: ProtectedSearchStorage,
    private val cipher: SettingsCipher,
    private val hostId: String
) {
    init {
        require(hostId.isNotBlank()) { "搜索设置缺少宿主身份" }
    }

    private val stateKey = "search.settings.v1"

    private fun credentialKey(ref: SearchCredentialRef) = "search.credential.v1.${ref.id}"
    private fun credentialMetaKey(ref: SearchCredentialRef) = "search.credential-meta.v1.${ref.id}"
    private fun endpointKey(ref: SearchEndpointRef) = "search.endpoint.v1.${ref.id}"

    fun snapshot(): SearchSettingsSnapshot = storage.transaction { snapshotOf(readState()) }

    fun bindingFor(actor: CapabilityActor): SearchBinding? = storage.transaction { readState().bindingFor(actor) }

    fun credentialMetadata(ref: SearchCredentialRef): SearchCredentialMetadata? = storage.transaction {
        readCredentialMetadata(ref)?.takeIf { it.ref.hostId == hostId }
    }

    fun endpointMetadata(ref: SearchEndpointRef): SearchEndpointMetadata? = storage.transaction {
        readEndpoint(ref)?.takeIf { it.ref.hostId == hostId }?.metadata()
    }

    /**
     * Internal inspection for the resolver. The returned endpoint URL and secret stay out of
     * [SearchSettingsSnapshot] and [com.mindtravel.reduction.capability.EffectiveCapabilities].
     */
    fun lease(
        bindingId: String,
        providerId: String,
        providerInstance: String,
        credentialRequired: Boolean,
        purpose: String,
        authorizationGeneration: String,
        workspaceGeneration: String
    ): SearchStorageLease = storage.transaction {
        val state = readState()
        val binding = state.bindings.singleOrNull { it.id == bindingId }
            ?: return@transaction SearchStorageLease(
                SearchBindingInspection(null, null, null, null, CapabilityReason.MISSING_BINDING), null)
        inspect(binding, state, providerId, providerInstance, credentialRequired, purpose,
            authorizationGeneration, workspaceGeneration, revealSecret = true)
    }

    /** Declaration-only view: validates metadata and revisions without opening the sealed secret. */
    fun inspectLease(
        bindingId: String,
        providerId: String,
        providerInstance: String,
        credentialRequired: Boolean,
        purpose: String,
        authorizationGeneration: String,
        workspaceGeneration: String
    ): SearchStorageLease = storage.transaction {
        val state = readState()
        val binding = state.bindings.singleOrNull { it.id == bindingId }
            ?: return@transaction SearchStorageLease(
                SearchBindingInspection(null, null, null, null, CapabilityReason.MISSING_BINDING), null)
        inspect(binding, state, providerId, providerInstance, credentialRequired, purpose,
            authorizationGeneration, workspaceGeneration, revealSecret = false)
    }

    /**
     * Reveals the sealed secret only after the send-boundary claim succeeds. The sealed record
     * must still equal the already-approved metadata; a partial write or swapped record with the
     * same revision must not redirect another provider/endpoint's secret.
     */
    fun revealSecret(expected: SearchCredentialMetadata): String = storage.transaction {
        val record = readCredential(expected.ref)
            ?: throw SearchSettingsException("missing_credential", "搜索凭据不存在")
        if (record.ref != expected.ref || record.ref.hostId != hostId ||
            record.providerId != expected.providerId || record.purpose != expected.purpose ||
            record.endpointRef != expected.endpointRef ||
            record.endpointRevision != expected.endpointRevision || record.revision != expected.revision) {
            throw SearchSettingsException("credential_incompatible", "凭据记录与已授权绑定不一致；原记录已保留")
        }
        record.secret
    }

    /** Current state for a saved handle; deletion, rebinding or a changed record revision all appear here. */
    fun currentLease(
        bindingId: String,
        providerId: String,
        providerInstance: String,
        credentialRequired: Boolean,
        purpose: String,
        authorizationGeneration: String,
        workspaceGeneration: String
    ): SearchStorageLease = lease(bindingId, providerId, providerInstance, credentialRequired, purpose,
        authorizationGeneration, workspaceGeneration)

    fun putBinding(binding: SearchBinding, expectedConfigurationRevision: Long? = null): SearchSettingsSnapshot =
        storage.transaction {
            val state = readState()
            checkRevision(state, expectedConfigurationRevision)
            require(binding.isFor(hostId)) { "搜索绑定引用了其他宿主的记录" }
            val previous = state.bindings.singleOrNull { it.id == binding.id }
            if (previous == null) require(binding.revision >= 1) { "新绑定修订号无效" }
            else require(binding.revision > previous.revision) { "搜索绑定修订号未增加" }
            val bindings = (state.bindings.filterNot { it.id == binding.id } + binding).sortedBy { it.id }
            val next = state.copy(revision = state.revision + 1, bindings = bindings,
                defaultBindingId = state.defaultBindingId ?: binding.id)
            writeState(validate(next))
            snapshotOf(next)
        }

    fun removeBinding(bindingId: String, expectedConfigurationRevision: Long? = null): SearchSettingsSnapshot =
        storage.transaction {
            val state = readState()
            checkRevision(state, expectedConfigurationRevision)
            require(state.bindings.any { it.id == bindingId }) { "搜索绑定不存在" }
            val next = state.copy(revision = state.revision + 1,
                bindings = state.bindings.filterNot { it.id == bindingId },
                defaultBindingId = state.defaultBindingId?.takeUnless { it == bindingId },
                overrides = state.overrides.filterValues { it != bindingId })
            writeState(validate(next))
            snapshotOf(next)
        }

    fun setDefaultBinding(bindingId: String?, expectedConfigurationRevision: Long? = null): SearchSettingsSnapshot =
        storage.transaction {
            val state = readState()
            checkRevision(state, expectedConfigurationRevision)
            require(bindingId == null || state.bindings.any { it.id == bindingId }) { "默认搜索绑定不存在" }
            val next = state.copy(revision = state.revision + 1, defaultBindingId = bindingId)
            writeState(validate(next))
            snapshotOf(next)
        }

    fun setRoleOverride(actor: CapabilityActor, bindingId: String?,
                        expectedConfigurationRevision: Long? = null): SearchSettingsSnapshot = storage.transaction {
        val state = readState()
        checkRevision(state, expectedConfigurationRevision)
        require(bindingId == null || state.bindings.any { it.id == bindingId }) { "角色搜索覆盖不存在" }
        val overrides = state.overrides.toMutableMap()
        if (bindingId == null) overrides.remove(actor) else overrides[actor] = bindingId
        val next = state.copy(revision = state.revision + 1, overrides = overrides.toSortedMapByActor())
        writeState(validate(next))
        snapshotOf(next)
    }

    fun setEnabled(bindingId: String, enabled: Boolean,
                   expectedBindingRevision: Long? = null): SearchSettingsSnapshot = storage.transaction {
        val state = readState()
        val binding = state.bindings.singleOrNull { it.id == bindingId } ?: throw SearchSettingsException(
            "missing_binding", "搜索绑定不存在")
        if (expectedBindingRevision != null) require(binding.revision == expectedBindingRevision) {
            "搜索绑定已被修改，请重新读取"
        }
        val nextBinding = binding.copy(enabled = enabled, revision = binding.revision + 1)
        val next = state.copy(revision = state.revision + 1,
            bindings = state.bindings.map { if (it.id == bindingId) nextBinding else it }.sortedBy { it.id })
        writeState(validate(next))
        snapshotOf(next)
    }

    fun putEndpoint(endpoint: SearchEndpointRecord, expectedRevision: Long? = null): SearchEndpointMetadata =
        storage.transaction {
            require(endpoint.ref.hostId == hostId) { "端点记录不属于当前宿主" }
            val previous = readEndpoint(endpoint.ref)
            if (expectedRevision != null) require(previous?.revision == expectedRevision) { "搜索端点已被修改，请重新读取" }
            if (previous == null) require(endpoint.revision >= 1) { "新端点修订号无效" }
            else require(endpoint.revision > previous.revision) { "搜索端点修订号未增加" }
            writeSealed(endpointKey(endpoint.ref), endpointJson(endpoint))
            endpoint.metadata()
        }

    /** A new address changes the endpoint revision; existing credentials remain bound to the old revision. */
    fun rotateEndpoint(ref: SearchEndpointRef, baseUrl: String,
                       expectedRevision: Long? = null): SearchEndpointMetadata = storage.transaction {
        require(ref.hostId == hostId) { "端点记录不属于当前宿主" }
        val previous = readEndpoint(ref) ?: throw SearchSettingsException("endpoint_unbound", "搜索端点不存在")
        if (expectedRevision != null) require(previous.revision == expectedRevision) { "搜索端点已被修改，请重新读取" }
        val next = previous.copy(baseUrl = baseUrl, revision = previous.revision + 1)
        writeSealed(endpointKey(ref), endpointJson(next))
        next.metadata()
    }

    fun putCredential(credential: SearchCredentialRecord,
                      expectedRevision: Long? = null): SearchCredentialMetadata = storage.transaction {
        require(credential.ref.hostId == hostId) { "凭据记录不属于当前宿主" }
        val endpoint = readEndpoint(credential.endpointRef)
            ?: throw SearchSettingsException("endpoint_unbound", "凭据引用的搜索端点不存在")
        require(endpoint.ref.hostId == hostId) { "凭据引用的端点不属于当前宿主" }
        require(endpoint.providerId == credential.providerId) { "凭据提供方与端点不符" }
        require(endpoint.revision == credential.endpointRevision) { "凭据未绑定当前端点版本" }
        validatePurpose(credential.purpose)
        val previous = readCredential(credential.ref)
        if (expectedRevision != null) require(previous?.revision == expectedRevision) { "搜索凭据已被修改，请重新读取" }
        if (previous == null) require(credential.revision >= 1) { "新凭据修订号无效" }
        else require(credential.revision > previous.revision) { "搜索凭据修订号未增加" }
        writeSealed(credentialKey(credential.ref), credentialJson(credential))
        write(credentialMetaKey(credential.ref), credential.metadata().metaJson().toString())
        credential.metadata()
    }

    /** Keeping the reference and binding revision unchanged while rotating the secret must invalidate old handles. */
    fun rotateCredential(ref: SearchCredentialRef, secret: String,
                         expectedRevision: Long? = null): SearchCredentialMetadata = storage.transaction {
        require(ref.hostId == hostId) { "凭据记录不属于当前宿主" }
        val previous = readCredential(ref) ?: throw SearchSettingsException("missing_credential", "搜索凭据不存在")
        if (expectedRevision != null) require(previous.revision == expectedRevision) { "搜索凭据已被修改，请重新读取" }
        val next = previous.copy(secret = secret, revision = previous.revision + 1)
        writeSealed(credentialKey(ref), credentialJson(next))
        write(credentialMetaKey(ref), next.metadata().metaJson().toString())
        next.metadata()
    }

    fun removeEndpoint(ref: SearchEndpointRef) = storage.transaction {
        readEndpoint(ref)?.let {
            require(it.ref.hostId == hostId) { "端点记录不属于当前宿主" }
            write(endpointKey(ref), null)
        }
    }

    fun removeCredential(ref: SearchCredentialRef) = storage.transaction {
        readCredentialMetadata(ref)?.let {
            require(it.ref.hostId == hostId) { "凭据记录不属于当前宿主" }
            write(credentialKey(ref), null)
            write(credentialMetaKey(ref), null)
        }
    }

    private fun ProtectedSearchTransaction.inspect(
        binding: SearchBinding,
        state: SearchConfiguration,
        providerId: String,
        providerInstance: String,
        credentialRequired: Boolean,
        purpose: String,
        authorizationGeneration: String,
        workspaceGeneration: String,
        revealSecret: Boolean = true
    ): SearchStorageLease {
        fun failure(reason: CapabilityReason, endpoint: SearchEndpointRecord? = null,
                    credential: SearchCredentialMetadata? = null) =
            SearchStorageLease(SearchBindingInspection(binding, endpoint, credential, null, reason), null)

        if (!binding.isFor(hostId) || binding.providerId != providerId)
            return failure(CapabilityReason.CREDENTIAL_INCOMPATIBLE)
        if (!binding.enabled) return failure(CapabilityReason.DISABLED_BY_SETTING)
        val endpoint = readEndpoint(binding.endpointRef)
            ?: return failure(CapabilityReason.ENDPOINT_UNBOUND)
        if (endpoint.ref.hostId != hostId || endpoint.ref != binding.endpointRef ||
            endpoint.providerId != binding.providerId)
            return failure(CapabilityReason.ENDPOINT_UNBOUND, endpoint)
        var secret: String? = null
        val credential = if (credentialRequired || binding.credentialRef != null) {
            val ref = binding.credentialRef ?: return failure(CapabilityReason.MISSING_CREDENTIAL, endpoint)
            if (ref.hostId != hostId) return failure(CapabilityReason.MISSING_CREDENTIAL, endpoint)
            val metadata = readCredentialMetadata(ref) ?: return failure(CapabilityReason.MISSING_CREDENTIAL, endpoint)
            if (metadata.ref.hostId != hostId) return failure(CapabilityReason.MISSING_CREDENTIAL, endpoint)
            if (metadata.providerId != binding.providerId ||
                metadata.endpointRef != binding.endpointRef ||
                metadata.endpointRevision != endpoint.revision ||
                metadata.purpose != purpose)
                return failure(CapabilityReason.CREDENTIAL_INCOMPATIBLE, endpoint, metadata)
            if (revealSecret && credentialRequired) {
                val record = readCredential(ref) ?: return failure(CapabilityReason.MISSING_CREDENTIAL, endpoint)
                if (record.revision != metadata.revision || record.secret.isBlank())
                    return failure(CapabilityReason.CREDENTIAL_INCOMPATIBLE, endpoint, metadata)
                secret = record.secret
            }
            metadata
        } else null
        val version = SearchBindingVersion(
            configurationRevision = state.revision,
            bindingRevision = binding.revision,
            credentialRevision = credential?.revision,
            endpointRevision = endpoint.revision,
            providerInstance = providerInstance,
            authorizationGeneration = authorizationGeneration,
            workspaceGeneration = workspaceGeneration,
            hostId = hostId
        )
        return SearchStorageLease(SearchBindingInspection(binding, endpoint, credential, version,
            CapabilityReason.READY), secret)
    }

    private fun ProtectedSearchTransaction.readState(): SearchConfiguration {
        val raw = read(stateKey) ?: return SearchConfiguration(
            revision = 0, hostId = hostId, defaultBindingId = null, overrides = emptyMap(), bindings = emptyList())
        val json = open(raw)
        require(json.keys().asSequence().toSet() == STATE_FIELDS) { "搜索设置字段与当前格式不符；原记录已保留" }
        require(json.searchInt("version") == 1) { "搜索设置版本不受支持；原记录已保留" }
        val stateHost = json.searchText("hostId")
        require(stateHost == hostId) { "搜索设置属于其他宿主；原记录已保留" }
        val revision = json.searchLong("revision")
        require(revision >= 0) { "搜索设置修订号无效" }
        val defaultBindingId = if (json.isNull("defaultBindingId")) null else json.searchText("defaultBindingId")
        val overridesJson = json.getJSONObject("overrides")
        val overrides = overridesJson.keys().asSequence().associate { wire ->
            val actor = CapabilityActor.fromWire(wire) ?: throw IllegalArgumentException("未知搜索角色：$wire")
            actor to overridesJson.getString(wire)
        }
        val array = json.getJSONArray("bindings")
        val bindings = (0 until array.length()).map { bindingFrom(array.getJSONObject(it)) }
        return validate(SearchConfiguration(1, revision, hostId, defaultBindingId, overrides, bindings))
    }

    private fun bindingFrom(json: JSONObject): SearchBinding {
        require(json.keys().asSequence().toSet() == BINDING_FIELDS) { "搜索绑定字段与当前格式不符；原记录已保留" }
        val endpointHost = json.searchText("endpointHost")
        val endpointId = json.searchText("endpointId")
        val credential = if (json.isNull("credentialHost") || json.isNull("credentialId")) null else
            SearchCredentialRef(json.searchText("credentialHost"), json.searchText("credentialId"))
        return SearchBinding(
            id = json.searchText("id"),
            enabled = json.searchBoolean("enabled"),
            providerId = json.searchText("providerId"),
            endpointRef = SearchEndpointRef(endpointHost, endpointId),
            credentialRef = credential,
            revision = json.searchLong("revision")
        )
    }

    private fun validate(state: SearchConfiguration): SearchConfiguration {
        require(state.version == 1 && state.hostId == hostId) { "搜索设置宿主或版本不符" }
        require(state.bindings.distinctBy { it.id }.size == state.bindings.size) { "搜索绑定 ID 重复" }
        require(state.bindings.all { it.isFor(hostId) }) { "搜索绑定引用了其他宿主的记录" }
        val ids = state.bindings.map { it.id }.toSet()
        require(state.defaultBindingId == null || state.defaultBindingId in ids) { "默认搜索绑定不存在" }
        require(state.overrides.values.all { it in ids }) { "角色搜索覆盖不存在" }
        return state
    }

    private fun ProtectedSearchTransaction.snapshotOf(state: SearchConfiguration): SearchSettingsSnapshot {
        val endpointRefs = state.bindings.map { it.endpointRef }.distinct()
        val credentialRefs = state.bindings.mapNotNull { it.credentialRef }.distinct()
        val endpoints = endpointRefs.mapNotNull { readEndpoint(it)?.takeIf { it.ref.hostId == hostId }?.metadata() }
        val credentials = credentialRefs.mapNotNull {
            readCredentialMetadata(it)?.takeIf { record -> record.ref.hostId == hostId }
        }
        return SearchSettingsSnapshot(hostId, state, credentials, endpoints)
    }

    private fun ProtectedSearchTransaction.readEndpoint(ref: SearchEndpointRef): SearchEndpointRecord? {
        val raw = read(endpointKey(ref)) ?: return null
        val json = open(raw)
        require(json.keys().asSequence().toSet() == ENDPOINT_FIELDS) { "搜索端点记录字段与当前格式不符" }
        require(json.searchInt("version") == 1) { "搜索端点记录版本不受支持" }
        val record = SearchEndpointRecord(
            SearchEndpointRef(json.searchText("hostId"), json.searchText("id")),
            json.searchText("providerId"), json.searchText("baseUrl"), json.searchLong("revision"))
        if (record.ref != ref) return null
        return record
    }

    private fun ProtectedSearchTransaction.readCredentialMetadata(ref: SearchCredentialRef): SearchCredentialMetadata? {
        val raw = read(credentialMetaKey(ref)) ?: return null
        val json = JSONObject(raw)
        require(json.keys().asSequence().toSet() == CREDENTIAL_META_FIELDS) { "搜索凭据元数据字段与当前格式不符" }
        val metadata = SearchCredentialMetadata(
            SearchCredentialRef(json.getJSONObject("ref").searchText("hostId"), json.getJSONObject("ref").searchText("id")),
            json.searchText("providerId"), json.searchText("purpose"),
            SearchEndpointRef(json.getJSONObject("endpointRef").searchText("hostId"),
                json.getJSONObject("endpointRef").searchText("id")),
            json.searchLong("endpointRevision"), json.searchLong("revision"))
        if (metadata.ref != ref) return null
        return metadata
    }

    private fun ProtectedSearchTransaction.readCredential(ref: SearchCredentialRef): SearchCredentialRecord? {
        val raw = read(credentialKey(ref)) ?: return null
        val json = open(raw)
        require(json.keys().asSequence().toSet() == CREDENTIAL_FIELDS) { "搜索凭据记录字段与当前格式不符" }
        require(json.searchInt("version") == 1) { "搜索凭据记录版本不受支持" }
        val record = SearchCredentialRecord(
            SearchCredentialRef(json.searchText("hostId"), json.searchText("id")),
            json.searchText("providerId"), json.searchText("purpose"),
            SearchEndpointRef(json.searchText("endpointHost"), json.searchText("endpointId")),
            json.searchLong("endpointRevision"), json.searchLong("revision"), json.searchText("secret"))
        if (record.ref != ref) return null
        return record
    }

    private fun ProtectedSearchTransaction.writeState(state: SearchConfiguration) =
        write(stateKey, cipher.seal(stateJson(state).toString()))

    private fun ProtectedSearchTransaction.writeSealed(key: String, json: JSONObject) =
        write(key, cipher.seal(json.toString()))

    private fun open(raw: String): JSONObject = try {
        JSONObject(cipher.open(raw))
    } catch (failure: SearchSettingsException) {
        throw failure
    } catch (failure: Throwable) {
        throw SearchSettingsException("invalid_format", "搜索设置密文无法读取；原记录已保留", failure)
    }

    private fun checkRevision(state: SearchConfiguration, expected: Long?) {
        if (expected != null) require(state.revision == expected) { "搜索设置已被修改，请重新读取" }
    }

    private fun stateJson(state: SearchConfiguration): JSONObject = JSONObject()
        .put("version", 1)
        .put("hostId", state.hostId)
        .put("revision", state.revision)
        .put("defaultBindingId", state.defaultBindingId ?: JSONObject.NULL)
        .put("overrides", state.overrides.toJson())
        .put("bindings", JSONArray(state.bindings.sortedBy { it.id }.map { binding ->
            JSONObject().put("id", binding.id).put("enabled", binding.enabled)
                .put("providerId", binding.providerId)
                .put("endpointHost", binding.endpointRef.hostId).put("endpointId", binding.endpointRef.id)
                .put("credentialHost", binding.credentialRef?.hostId ?: JSONObject.NULL)
                .put("credentialId", binding.credentialRef?.id ?: JSONObject.NULL)
                .put("revision", binding.revision)
        }))

    private fun endpointJson(endpoint: SearchEndpointRecord): JSONObject = JSONObject()
        .put("version", 1).put("hostId", endpoint.ref.hostId).put("id", endpoint.ref.id)
        .put("providerId", endpoint.providerId).put("baseUrl", endpoint.baseUrl).put("revision", endpoint.revision)

    private fun credentialJson(credential: SearchCredentialRecord): JSONObject = JSONObject()
        .put("version", 1).put("hostId", credential.ref.hostId).put("id", credential.ref.id)
        .put("providerId", credential.providerId).put("purpose", credential.purpose)
        .put("endpointHost", credential.endpointRef.hostId).put("endpointId", credential.endpointRef.id)
        .put("endpointRevision", credential.endpointRevision).put("revision", credential.revision)
        .put("secret", credential.secret)

    private fun validatePurpose(purpose: String) {
        require(purpose == "search") { "搜索凭据用途必须为 search" }
    }

    private fun Map<CapabilityActor, String>.toSortedMapByActor(): Map<CapabilityActor, String> =
        entries.sortedBy { it.key.wire }.associate { it.key to it.value }

    private companion object {
        val STATE_FIELDS = setOf("version", "hostId", "revision", "defaultBindingId", "overrides", "bindings")
        val BINDING_FIELDS = setOf("id", "enabled", "providerId", "endpointHost", "endpointId",
            "credentialHost", "credentialId", "revision")
        val ENDPOINT_FIELDS = setOf("version", "hostId", "id", "providerId", "baseUrl", "revision")
        val CREDENTIAL_FIELDS = setOf("version", "hostId", "id", "providerId", "purpose",
            "endpointHost", "endpointId", "endpointRevision", "revision", "secret")
        val CREDENTIAL_META_FIELDS = setOf("ref", "providerId", "purpose", "endpointRef", "endpointRevision", "revision")
    }
}

private fun JSONObject.searchText(key: String): String =
    get(key) as? String ?: throw IllegalArgumentException("字段 $key 需要字符串")
private fun JSONObject.searchBoolean(key: String): Boolean =
    get(key) as? Boolean ?: throw IllegalArgumentException("字段 $key 需要布尔值")
private fun JSONObject.searchLong(key: String): Long =
    (get(key) as? Number)?.toLong() ?: throw IllegalArgumentException("字段 $key 需要整数")
private fun JSONObject.searchInt(key: String): Int =
    (get(key) as? Number)?.toInt() ?: throw IllegalArgumentException("字段 $key 需要整数")

private fun Map<CapabilityActor, String>.toJson(): JSONObject = JSONObject().apply {
    entries.sortedBy { it.key.wire }.forEach { (actor, id) -> put(actor.wire, id) }
}
