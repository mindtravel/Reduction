package com.mindtravel.reduction.runtime.api.capability

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject

/** A host capability has one stable wire name shared by declarations, execution and diagnostics. */
enum class CapabilityId(val wire: String) {
    WEB_SEARCH("web_search")
}

/**
 * The real actor of a turn. It is not inferred from the model that happens to produce the call:
 * Orchestrator consultation, worker execution and assistant delegation have different upper limits.
 */
enum class CapabilityActor(val wire: String) {
    ASSISTANT("assistant"),
    ORCHESTRATOR("orchestrator"),
    WORKER("worker"),
    WINDOWS_API_WORKER("windowsApiWorker"),
    WINDOWS_CODEX_WORKER("windowsCodexWorker"),
    PERSONAL("personal");

    companion object {
        /** Older clients and traces may still name the pre-worker spellings. */
        private val retiredWires = mapOf(
            "windowsApiStaff" to WINDOWS_API_WORKER,
            "windowsCodexStaff" to WINDOWS_CODEX_WORKER
        )

        fun fromWire(value: String): CapabilityActor? =
            entries.singleOrNull { it.wire == value } ?: retiredWires[value]
    }
}

/** A turn phase inside a role. Consultation is Orchestrator-only; execution is shared where the policy allows it. */
enum class CapabilityPhase(val wire: String) {
    PLAN("plan"),
    SUPERVISE("supervise"),
    REPORT("report"),
    EXECUTE("execute"),
    CONSULT("consult"),
    ASSISTANT("assistant"),
    NONE("none");

    companion object {
        fun fromWire(value: String): CapabilityPhase? = entries.singleOrNull { it.wire == value }
    }
}

/** Safe, non-secret context carried by every capability decision. */
data class CapabilityContext(
    val capability: CapabilityId,
    val actor: CapabilityActor,
    val phase: CapabilityPhase,
    val workspaceId: String,
    val executionGeneration: String,
    val deviceGeneration: String,
    val authorizationGeneration: String,
    val hostId: String
) {
    init {
        require(workspaceId.isNotBlank()) { "workspaceId 为空" }
        require(executionGeneration.isNotBlank()) { "executionGeneration 为空" }
        require(deviceGeneration.isNotBlank()) { "deviceGeneration 为空" }
        require(authorizationGeneration.isNotBlank()) { "authorizationGeneration 为空" }
        require(hostId.isNotBlank()) { "hostId 为空" }
    }
}

/** The call context cannot grant a capability; it only records what the resolver already authorised. */
data class CapabilityCallContext(
    val capability: CapabilityId,
    val actor: CapabilityActor,
    val phase: CapabilityPhase,
    val workspaceId: String,
    val executionGeneration: String,
    val deviceGeneration: String,
    val authorizationGeneration: String,
    val hostId: String,
    val callId: String,
    val bindingVersion: String?,
    val cancellation: CancelSignal? = null
) {
    init {
        require(callId.isNotBlank()) { "callId 为空" }
    }

    fun decisionContext(): CapabilityContext = CapabilityContext(
        capability, actor, phase, workspaceId, executionGeneration, deviceGeneration,
        authorizationGeneration, hostId
    )
}

/** Structured reasons. READY means the local configuration and policy allow an attempt, nothing more. */
enum class CapabilityReason(val wire: String) {
    READY("ready"),
    DISABLED_BY_SETTING("disabled_by_setting"),
    ROLE_NOT_SUPPORTED("role_not_supported"),
    PHASE_NOT_SUPPORTED("phase_not_supported"),
    DENIED_BY_WORKSPACE("denied_by_workspace"),
    PROVIDER_UNSUPPORTED("provider_unsupported"),
    PROVIDER_NOT_INSTALLED("provider_not_installed"),
    MISSING_BINDING("missing_binding"),
    MISSING_CREDENTIAL("missing_credential"),
    CREDENTIAL_INCOMPATIBLE("credential_incompatible"),
    ENDPOINT_UNBOUND("endpoint_unbound"),
    BINDING_CHANGED("binding_changed"),
    PERMISSION_DENIED("permission_denied")
}

/** The declaration a model may see. It never contains a provider secret or a private endpoint. */
data class CapabilityToolDeclaration(
    val name: String,
    val capability: CapabilityId,
    val protocolVersion: Int,
    val factoryId: String,
    val dependencies: Set<String> = emptySet(),
    val credentialRequired: Boolean = true
) {
    init {
        require(name.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "工具名无效：$name" }
        require(protocolVersion >= 1) { "协议版本无效" }
        require(factoryId.isNotBlank()) { "缺少工具工厂" }
    }
}

/** Every relevant capability appears, with either READY or the reason it is not callable. */
data class CapabilityCatalogEntry(
    val capability: CapabilityId,
    val declaration: CapabilityToolDeclaration?,
    val availability: CapabilityReason,
    val bindingVersion: String? = null,
    val providerId: String? = null
) {
    init {
        require(availability != CapabilityReason.READY || declaration != null) {
            "可调用能力必须有工具声明"
        }
    }

    fun toSafeJson(): JSONObject = JSONObject()
        .put("capability", capability.wire)
        .put("availability", availability.wire)
        .apply {
            declaration?.let {
                put("tool", JSONObject().put("name", it.name).put("protocolVersion", it.protocolVersion)
                    .put("factoryId", it.factoryId).put("credentialRequired", it.credentialRequired)
                    .put("dependencies", org.json.JSONArray(it.dependencies.sorted())))
            }
            bindingVersion?.let { put("bindingVersion", it) }
            providerId?.let { put("providerId", it) }
        }
}

/**
 * One safe snapshot decides the model declaration, the callable directory and the UI status.
 * The same resolver result also owns the bound execution service, so a declared tool always has a factory.
 */
data class EffectiveCapabilities(
    val version: Int = 1,
    val context: CapabilityContext,
    val catalog: List<CapabilityCatalogEntry>,
    val bindingVersion: String? = null
) {
    val callable: List<CapabilityCatalogEntry> get() = catalog.filter { it.availability == CapabilityReason.READY }
    val unavailable: List<CapabilityCatalogEntry> get() = catalog.filter { it.availability != CapabilityReason.READY }

    fun reasonFor(capability: CapabilityId): CapabilityReason =
        catalog.singleOrNull { it.capability == capability }?.availability ?: CapabilityReason.ROLE_NOT_SUPPORTED

    fun toSafeJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("context", JSONObject()
            .put("capability", context.capability.wire)
            .put("actor", context.actor.wire)
            .put("phase", context.phase.wire)
            .put("workspace", context.workspaceId)
            .put("executionGeneration", context.executionGeneration)
            .put("deviceGeneration", context.deviceGeneration)
            .put("authorizationGeneration", context.authorizationGeneration)
            .put("hostId", context.hostId))
        .put("catalog", org.json.JSONArray(catalog.map { it.toSafeJson() }))
        .apply { bindingVersion?.let { put("bindingVersion", it) } }
}
