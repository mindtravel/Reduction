package com.mindtravel.reduction.runtime.api.services

import java.io.File

/**
 * The five independently configured service capabilities. A provider may implement more than one
 * of them, but each binding keeps its own endpoint, credential reference and revision.
 */
enum class ServiceCapability(val id: String) {
    MODEL_ORCHESTRATOR("model.orchestrator"),
    SEARCH("search"),
    ASR("asr"),
    TTS("tts"),
    REALTIME("realtime")
}

enum class ServiceCredentialRequirement { REQUIRED, NONE }

enum class ServiceOutcomeStatus { SUCCEEDED, FAILED }

enum class ServicePrincipalKind { TOOL_ACCESS, USER_INTENT }

enum class ServiceFailureReason {
    NOT_CONFIGURED,
    MISSING_CREDENTIAL,
    UNSUPPORTED_CAPABILITY,
    CONTEXT_INVALIDATED,
    REVISION_CONFLICT,
    PROVIDER_AUTH,
    INVALID_ARGUMENTS,
    PERMISSION,
    CANCELLED
}

data class ServiceProviderDefinition(
    val id: String,
    val capabilities: Set<ServiceCapability>,
    val credentialRequirement: ServiceCredentialRequirement = ServiceCredentialRequirement.REQUIRED
)

data class ServiceBindingDraft(
    val provider: String,
    val endpoint: String,
    val credentialRef: String?,
    val enabled: Boolean = true,
    val model: String? = null
)

data class ServiceBindingView(val value: ServiceBindingDraft, val revision: String)

data class ServiceConfigurationSnapshot(
    val libraryId: String,
    val revision: String,
    /** Includes a non-empty revision for every capability, configured or not. */
    val bindingRevisions: Map<ServiceCapability, String>,
    val bindings: Map<ServiceCapability, ServiceBindingView>,
    /** Independent assistant/orchestrator/worker model revisions; MODEL_ORCHESTRATOR never replaces this map. */
    val modelRoleRevisions: Map<String, String>,
    val legacyVoiceKeyPresent: Boolean
)

sealed interface ServiceConfigurationChange {
    data class PutCredential(
        val reference: String,
        val value: String,
        val capability: ServiceCapability,
        val provider: String,
        val allowedEndpoint: String
    ) : ServiceConfigurationChange

    data class SaveBinding(
        val capability: ServiceCapability,
        val value: ServiceBindingDraft,
        val expectedRevision: String
    ) : ServiceConfigurationChange

    data class DisableBinding(
        val capability: ServiceCapability,
        val expectedRevision: String
    ) : ServiceConfigurationChange

    data class ImportLegacyVoiceKey(val value: String) : ServiceConfigurationChange
    data class SwitchLibrary(val libraryId: String) : ServiceConfigurationChange
}

data class ServiceConfigurationResult(
    val accepted: Boolean,
    val snapshot: ServiceConfigurationSnapshot,
    val reason: ServiceFailureReason? = null
)

/** Host-authority facts. None of these fields is model supplied. */
data class ServiceHostIdentity(
    val actor: String = "ORCHESTRATOR",
    val executionProfile: String = "windows-api",
    val resourceScope: Set<String> = setOf("public-research"),
    val libraryId: String = "library-a",
    val workspaceId: String = "workspace-a",
    val stage: String = "execution",
    val attemptId: String = "attempt-a",
    val generation: Long = 1,
    val grantRevision: String = "grant-a",
    val catalogRevision: String = "catalog-a"
)

enum class ServiceUserIntentAction { RECORD_FOR_ASR, PREVIEW_TTS }

data class ServiceUserIntentLease(
    val id: String,
    val action: ServiceUserIntentAction,
    val generation: Long,
    val libraryId: String,
    val hostId: String = "fixture-host"
)

sealed interface ServiceCallerContext {
    val configuration: ServiceConfigurationSnapshot

    data class ToolAccess(
        val host: ServiceHostIdentity,
        override val configuration: ServiceConfigurationSnapshot
    ) : ServiceCallerContext

    data class UserIntent(
        val lease: ServiceUserIntentLease,
        override val configuration: ServiceConfigurationSnapshot
    ) : ServiceCallerContext
}

sealed interface ServiceRequest {
    data class Call(
        val capability: ServiceCapability,
        val input: String,
        val requestId: String
    ) : ServiceRequest

    data class RealtimeTool(
        val eventEpoch: Long,
        val callId: String,
        val argumentsJson: String,
        val requestId: String,
        val toolId: String = "fixture_lookup"
    ) : ServiceRequest
}

data class ServiceOutcome(
    val status: ServiceOutcomeStatus,
    val requestId: String,
    val text: String,
    val reason: ServiceFailureReason? = null,
    val errorCode: String? = null,
    val resultCount: Int? = null
)

/** Facts observed at the injected transport boundary, not reconstructed from expected inputs. */
data class ServiceProviderCall(
    val capability: ServiceCapability,
    val provider: String,
    val endpoint: String,
    val credentialUsed: String?,
    val input: String,
    val requestId: String
)

data class ServiceSearchHit(val title: String, val url: String, val summary: String)

data class ServiceBackendReply(
    val statusCode: Int = 200,
    val text: String = "fixture response",
    val searchResults: List<ServiceSearchHit> = listOf(
        ServiceSearchHit("Fixture", "https://evidence.invalid/item", "observed summary")
    )
)

fun interface ServiceProviderBackend {
    fun call(request: ServiceProviderCall): ServiceBackendReply
}

fun interface ServiceClock {
    fun nowMillis(): Long
}

fun interface ServiceToolProbe {
    fun execute(argumentsJson: String): String
}

data class ServiceCredentialReadObservation(val reference: String)

/** Passive instrumentation at the protected-store/resolver secret-access boundary; no secret values. */
fun interface ServiceCredentialReadProbe {
    fun observed(read: ServiceCredentialReadObservation)
}

data class ServiceAuditEvent(
    val requestId: String,
    val capability: ServiceCapability,
    val provider: String,
    val bindingRevision: String,
    val query: String?,
    val status: ServiceOutcomeStatus,
    val errorCode: String?,
    val resultCount: Int?,
    val startedAtMillis: Long,
    val completedAtMillis: Long,
    val principalKind: ServicePrincipalKind,
    val actor: String?,
    val intentLeaseId: String?,
    val attemptId: String,
    val libraryId: String,
    val grantRevision: String,
    val configurationRevision: String,
    /** Exact stored result material used by the receipt SHA-256 calculation. */
    val digestMaterial: String,
    val contentDigest: String
)

data class ServiceAuditSnapshot(
    val events: List<ServiceAuditEvent>,
    /** Actual persisted/displayable records, including error text, not a redacted reconstruction. */
    val serializedRecords: String
)

/** Reads the host-owned attempt/lease authority. Binding never writes back into it. */
interface ServiceHostAuthority {
    fun current(): ServiceHostIdentity
    fun userIntent(): ServiceUserIntentLease?
}

interface ServiceSession : AutoCloseable {
    fun invoke(request: ServiceRequest): ServiceOutcome
    override fun close()
}

/** The production service binding/session layer with an injected provider transport port. */
interface ServiceBindings : AutoCloseable {
    fun snapshot(): ServiceConfigurationSnapshot
    fun configure(change: ServiceConfigurationChange): ServiceConfigurationResult
    fun bind(context: ServiceCallerContext): ServiceSession
    fun audit(): ServiceAuditSnapshot
    override fun close()
}

/** Creates the production layer inside an isolated root. */
fun interface ServiceBindingsFactory {
    fun open(root: File, environment: ServiceEnvironment): ServiceBindings
}

data class ServiceEnvironment(
    val providers: List<ServiceProviderDefinition>,
    val backend: ServiceProviderBackend,
    val clock: ServiceClock,
    val host: ServiceHostAuthority,
    val credentialReadProbe: ServiceCredentialReadProbe,
    val toolProbe: ServiceToolProbe
)
