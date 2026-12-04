package com.mindtravel.reduction.runtime.api.toolaccess

import com.mindtravel.reduction.runtime.api.model.ToolSpec

/** The only actors a host attempt may represent. Profiles and resource scopes are separate facts. */
enum class ToolActor { ASSISTANT, ORCHESTRATOR, WORKER }

enum class ToolSource { BUILTIN, NATIVE, PACKAGE, MATERIAL, CARD, MANAGEMENT, STAGE }

/** Host-owned canonical definition. It never grants a user or role by itself. */
data class ToolManifest(
    val id: String,
    /** Canonical full declaration. Supplied ToolSpec preserves the complete JSON Schema. */
    val spec: ToolSpec,
    val actors: Set<ToolActor>,
    val executionProfiles: Set<String>,
    val resourceScopes: Set<String>,
    val stages: Set<String>,
    val source: ToolSource,
    val ownerId: String,
    val revision: String,
    val credentialRef: String? = null,
    val effect: String = "external_read"
) {
    init {
        require(id.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "工具 ID 无效" }
        require(ownerId.isNotBlank()) { "工具来源为空" }
        require(revision.isNotBlank()) { "工具定义修订为空" }
        require(actors.isNotEmpty()) { "工具未声明 actor" }
        require(executionProfiles.isNotEmpty()) { "工具未声明执行 profile" }
        require(resourceScopes.isNotEmpty()) { "工具未声明资源范围" }
        require(stages.isNotEmpty()) { "工具未声明阶段" }
    }

    fun freeze() = copy(
        spec = ToolSpec.fromDeclaration(spec.toJson()), actors = actors.toSet(),
        executionProfiles = executionProfiles.toSet(), resourceScopes = resourceScopes.toSet(),
        stages = stages.toSet())
}

data class ToolAccessHost(
    val actor: ToolActor,
    val executionProfile: String,
    val resourceScope: Set<String>,
    val libraryId: String,
    val workspaceId: String,
    val stage: String,
    val ticketId: String,
    val nodeId: String,
    val attemptId: String,
    val generation: Long,
    val grantRevision: String,
    val catalogRevision: String,
    val pairedDeviceId: String? = null,
    val pairingGeneration: Long? = null
) {
    init {
        require(executionProfile.isNotBlank()) { "执行 profile 为空" }
        require(libraryId.isNotBlank() && workspaceId.isNotBlank()) { "库或工作区为空" }
        require(stage.isNotBlank()) { "stage 为空" }
        require(attemptId.isNotBlank()) { "attempt 为空" }
        require(generation >= 0) { "attempt generation 无效" }
        require(grantRevision.isNotBlank() && catalogRevision.isNotBlank()) { "授权或目录修订为空" }
    }

    fun freeze() = copy(resourceScope = resourceScope.toSet())
}

data class ToolAccessConfiguration(
    val revision: String,
    val bindingRevisions: Map<String, String> = emptyMap(),
    val credentialVersions: Map<String, String> = emptyMap(),
    val value: String = ""
) {
    init { require(revision.isNotBlank()) { "配置修订为空" } }
    fun freeze() = copy(bindingRevisions = bindingRevisions.toMap(), credentialVersions = credentialVersions.toMap())
}

data class ToolAccessContext(
    val host: ToolAccessHost,
    val configuration: ToolAccessConfiguration
) {
    fun freeze() = ToolAccessContext(host.freeze(), configuration.freeze())
}

enum class ToolEntryPoint { ORCHESTRATOR_STAGE, ORCHESTRATOR_NODE, WORKER_NODE, PAIRED_CONSULT }

data class ToolAttemptRecord(
    val recordId: String,
    val host: ToolAccessHost,
    val entryPoint: ToolEntryPoint?
) {
    fun freeze() = copy(host = host.freeze())
}

enum class ToolAccessReason {
    PERMISSION, INVALID_CONTEXT, CONTEXT_INVALIDATED, CONFIGURATION_CHANGED,
    INVALID_ARGUMENTS, DUPLICATE_TOOL, CANCELLED, RESOURCE_NOT_RELEASED, UNKNOWN_TOOL,
    EFFECT_FAILED, UNIMPLEMENTED_ENTRYPOINT
}

enum class ToolAccessStatus { SUCCEEDED, FAILED }
enum class ToolEffectState { NOT_STARTED, IN_FLIGHT, COMMITTED, UNKNOWN }
enum class ToolSessionState { BOUND, ACTIVE, INVALIDATED, CLOSING, UNRELEASED, CLOSED }

data class ToolAccessCall(val id: String, val toolId: String, val arguments: Map<String, Any?>)

data class ToolAccessOutcome(
    val callId: String,
    val status: ToolAccessStatus,
    val reason: ToolAccessReason? = null,
    val result: String? = null,
    val effect: ToolEffectState = ToolEffectState.NOT_STARTED,
    val rawErrorCode: String? = null
)

data class ToolAccessBatchOutcome(
    val accepted: Boolean,
    val outcomes: List<ToolAccessOutcome>,
    val reason: ToolAccessReason? = null
)

data class ToolAccessLifecycle(val state: ToolSessionState, val resourcesExited: Boolean)

data class ToolAccessDeclaration(val id: String, val spec: ToolSpec)

data class ToolCatalog(val revision: String, val ids: Set<String>)

data class ToolComposition(val accepted: Boolean, val catalog: ToolCatalog, val reason: ToolAccessReason? = null)

data class ToolBinding(val session: ToolAccessSession?, val reason: ToolAccessReason? = null)

data class ToolEntryEvidence(
    val entryPoint: ToolEntryPoint,
    val hostRequestId: String,
    val attemptRecordId: String,
    val actualHost: ToolAccessHost,
    val modelRequestTools: Set<String>
)

data class ToolAuditRecord(
    val callId: String,
    val toolId: String,
    val actor: ToolActor,
    val attemptId: String,
    val generation: Long,
    val grantRevision: String,
    val configurationRevision: String,
    val status: ToolAccessStatus,
    val reason: ToolAccessReason?,
    val effect: ToolEffectState,
    val effectReceipt: String? = null
)

data class ToolAuditSnapshot(val records: List<ToolAuditRecord>, val serializedRecords: String)

data class ToolEffectInvocation(
    val call: ToolAccessCall,
    val host: ToolAccessHost,
    val credentialUsed: String? = null
) {
    override fun toString(): String =
        "ToolEffectInvocation(call=$call, host=$host, credentialUsed=${if (credentialUsed == null) "null" else "<redacted>"})"
}

data class ToolEffectReply(val result: String, val effectReceipt: String)

fun interface ToolEffects {
    fun execute(invocation: ToolEffectInvocation): ToolEffectReply
}

fun interface ToolCredentialResolver {
    fun resolve(reference: String): String
}

interface ToolOwnedResource {
    fun requestStop()
    fun awaitExit(timeoutMillis: Long): Boolean
}

fun interface ToolResourceFactory {
    fun acquire(attemptId: String): ToolOwnedResource
}

fun interface ToolClock {
    fun nowMillis(): Long
}

interface ToolAccessAuthority {
    fun host(): ToolAccessHost
    fun attempt(attemptId: String): ToolAttemptRecord?
    fun configuration(): ToolAccessConfiguration
    /** Current host-owned grant set. It is authority data, not a model-supplied field. */
    fun grantedTools(): Set<String>
}

interface ToolAccessSession : AutoCloseable {
    fun declarations(): List<ToolAccessDeclaration>
    fun invoke(call: ToolAccessCall): ToolAccessOutcome
    fun invokeBatch(calls: List<ToolAccessCall>): ToolAccessBatchOutcome
    fun cachedHandle(toolId: String): (ToolAccessCall) -> ToolAccessOutcome
    fun cancel()
    fun lifecycle(): ToolAccessLifecycle
}
