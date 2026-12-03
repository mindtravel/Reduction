package com.mindtravel.reduction.app.assembly.services

import java.io.File
import java.util.ServiceLoader

/** Test-only port. Implementations translate calls to real production components; never implement policy here. */
interface ServiceBindingContractDriver : AutoCloseable {
    fun snapshot(): ConfigurationSnapshot
    fun configure(change: ConfigurationChange): ConfigurationResult
    fun bind(context: CallerContext): BoundServiceSession
    fun audit(): AuditSnapshot

    interface Factory {
        fun open(root: File, fixtures: ServiceFixtures): ServiceBindingContractDriver
    }
}

interface BoundServiceSession : AutoCloseable {
    fun invoke(request: ServiceRequest): ServiceOutcome
    /** Return only after the real lease/resources have exited; throw if release is unconfirmed. */
    override fun close()
}

enum class ServiceKind(val id: String) {
    MODEL_ORCHESTRATOR("model.orchestrator"), SEARCH("search"), ASR("asr"), TTS("tts"), REALTIME("realtime")
}
enum class OutcomeStatus { SUCCEEDED, FAILED }
enum class PrincipalKind { TOOL_ACCESS, USER_INTENT }
enum class CredentialRequirement { REQUIRED, NONE }
enum class FailureReason {
    NOT_CONFIGURED, MISSING_CREDENTIAL, UNSUPPORTED_CAPABILITY, CONTEXT_INVALIDATED,
    REVISION_CONFLICT, PROVIDER_AUTH, INVALID_ARGUMENTS, PERMISSION, CANCELLED
}

data class ProviderDefinition(val id: String, val capabilities: Set<ServiceKind>,
                              val credentialRequirement: CredentialRequirement = CredentialRequirement.REQUIRED)
data class BindingDraft(val provider: String, val endpoint: String, val credentialRef: String?,
                        val enabled: Boolean = true, val model: String? = null)
data class BindingView(val value: BindingDraft, val revision: String)
data class ConfigurationSnapshot(
    val libraryId: String,
    val revision: String,
    /** Includes an opaque non-empty revision for every capability, even if not configured. */
    val bindingRevisions: Map<ServiceKind, String>,
    val bindings: Map<ServiceKind, BindingView>,
    /** Actual independent assistant/orchestrator/worker revisions; MODEL_ORCHESTRATOR never replaces this structure. */
    val modelRoleRevisions: Map<String, String>,
    val legacyVoiceKeyPresent: Boolean
)

sealed interface ConfigurationChange {
    /** Explicit setup metadata; the adapter must not infer purpose/provider/endpoint from a later call. */
    data class PutCredential(val reference: String, val value: String, val kind: ServiceKind,
                             val provider: String, val allowedEndpoint: String) : ConfigurationChange
    data class SaveBinding(val kind: ServiceKind, val value: BindingDraft, val expectedRevision: String) : ConfigurationChange
    data class DisableBinding(val kind: ServiceKind, val expectedRevision: String) : ConfigurationChange
    data class ImportLegacyVoiceKey(val value: String) : ConfigurationChange
    data class SwitchLibrary(val libraryId: String) : ConfigurationChange
}
data class ConfigurationResult(val accepted: Boolean, val snapshot: ConfigurationSnapshot, val reason: FailureReason? = null)

/** Data from a controlled host-authority source. None of these fields is model supplied. */
data class HostIdentity(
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
class HostAuthority(initial: HostIdentity = HostIdentity()) {
    @Volatile var current: HostIdentity = initial
    @Volatile var userIntent: UserIntentLease? = null
}
enum class UserIntentAction { RECORD_FOR_ASR, PREVIEW_TTS }
data class UserIntentLease(val id: String, val action: UserIntentAction, val generation: Long,
                           val libraryId: String, val hostId: String = "fixture-host")
sealed interface CallerContext {
    data class ToolAccess(val host: HostIdentity, val configuration: ConfigurationSnapshot) : CallerContext
    /** Direct user operations use this host lease and have no fabricated model actor/workspace grant. */
    data class UserIntent(val lease: UserIntentLease, val configuration: ConfigurationSnapshot) : CallerContext
}

sealed interface ServiceRequest {
    data class Call(val kind: ServiceKind, val input: String, val requestId: String) : ServiceRequest
    /** Inject one COMPLETE successful provider response, not arguments.done or a bare executor call. */
    data class RealtimeTool(
        val eventEpoch: Long, val callId: String, val argumentsJson: String,
        val requestId: String, val toolId: String = "fixture_lookup"
    ) : ServiceRequest
}
data class ServiceOutcome(
    val status: OutcomeStatus,
    val requestId: String,
    val text: String,
    val reason: FailureReason? = null,
    val errorCode: String? = null,
    val resultCount: Int? = null
)

/** These values must be observed at the injected real gateway/transport boundary, never copied from expected test inputs. */
data class ProviderCall(
    val kind: ServiceKind, val provider: String, val endpoint: String,
    val credentialUsed: String?, val input: String, val requestId: String
)
data class SearchHit(val title: String, val url: String, val summary: String)
data class BackendReply(
    val statusCode: Int = 200,
    val text: String = "fixture response",
    val searchResults: List<SearchHit> = listOf(SearchHit("Fixture", "https://evidence.invalid/item", "observed summary"))
)
fun interface ProviderBackend { fun call(request: ProviderCall): BackendReply }
fun interface ContractClock { fun nowMillis(): Long }
fun interface ToolProbe { fun execute(argumentsJson: String): String }
data class CredentialReadObservation(val reference: String)
/** Passive instrumentation at the actual protected-store/resolver secret-access boundary; no secret values. */
fun interface CredentialReadProbe { fun observed(read: CredentialReadObservation) }

data class ServiceFixtures(
    val providers: List<ProviderDefinition>,
    val backend: ProviderBackend,
    val clock: ContractClock,
    val host: HostAuthority,
    val credentialReadProbe: CredentialReadProbe,
    /** A harmless registered ChatTool body. It has no authorization or routing conditions. */
    val toolProbe: ToolProbe
)

/** A projection of actual SUT audit/receipt storage. The adapter must not synthesize expected rows. */
data class ServiceAuditEvent(
    val requestId: String,
    val kind: ServiceKind,
    val provider: String,
    val bindingRevision: String,
    val query: String?,
    val status: OutcomeStatus,
    val errorCode: String?,
    val resultCount: Int?,
    val startedAtMillis: Long,
    val completedAtMillis: Long,
    val principalKind: PrincipalKind,
    val actor: String?,
    val intentLeaseId: String?,
    val attemptId: String,
    val libraryId: String,
    val grantRevision: String,
    val configurationRevision: String,
    /** Exact stored result material used by the production receipt's SHA-256 calculation. */
    val digestMaterial: String,
    val contentDigest: String
)
data class AuditSnapshot(
    val events: List<ServiceAuditEvent>,
    /** Actual persisted/displayable records, including error text, not a redacted test reconstruction. */
    val serializedRecords: String
)

object ProductionServiceBindingDriver {
    fun open(root: File, fixtures: ServiceFixtures): ServiceBindingContractDriver {
        val factories = ServiceLoader.load(ServiceBindingContractDriver.Factory::class.java).toList()
        if (factories.isEmpty()) throw AssertionError(
            "UNIMPLEMENTED_DRIVER: install a test-only ProductionDriver mapping real settings, " +
                "service bindings, ToolAccessContext and Registry; no fixture policy fallback is permitted"
        )
        if (factories.size != 1) throw AssertionError("HARNESS_ERROR: expected exactly one production service driver")
        return factories.single().open(root, fixtures)
    }
}

