package com.mindtravel.reduction.app.assembly.toolaccess

import java.io.File
import java.util.ServiceLoader

/**
 * Test-only SPI. The Factory maps to real Registry/WorkspaceTools/Office/Authority components.
 * It must not implement role checks, schema checks, invalidation, effect accounting or routing.
 */
interface ToolAccessContractDriver : AutoCloseable {
    /** One atomic composition across every source. Failure keeps the previous catalog intact. */
    fun compose(definitions: List<AccessDefinition>): AccessComposition
    fun catalog(): AccessCatalog
    fun bind(context: AccessContext): AccessBinding
    /** Drives the actual host entry with a controlled complete model response; not bind() with a label. */
    fun enter(entryPoint: AccessEntryPoint, context: AccessContext): AccessBinding
    /** Real model-request declarations plus independently read host attempt/paired identities. */
    fun entryEvidence(): List<AccessEntryEvidence>
    /** Read actual production audit/ledger records, not reconstructed expected rows. */
    fun audit(): AccessAuditSnapshot

    interface Factory {
        fun open(tempRoot: File, fixtures: AccessFixtures): ToolAccessContractDriver
    }
}

interface BoundToolAccess : AutoCloseable {
    /** Immutable projection for this binding, even after its authority becomes invalid. */
    fun declarations(): List<AccessDeclaration>
    fun invoke(call: AccessCall): AccessOutcome
    /** Maps the real complete-batch validation/execution entry, not a loop over invoke(). */
    fun invokeBatch(calls: List<AccessCall>): AccessBatchOutcome
    fun cachedHandle(toolId: String): AccessToolHandle
    fun cancel()
    fun lifecycle(): AccessLifecycle
}
fun interface AccessToolHandle { fun invoke(call: AccessCall): AccessOutcome }

enum class AccessSource { BUILTIN, NATIVE, PACKAGE, MATERIAL, CARD, MANAGEMENT, STAGE }
enum class AccessEntryPoint { ORCHESTRATOR_STAGE, ORCHESTRATOR_NODE, WORKER_NODE, PAIRED_CONSULT }
enum class AccessValueType { TEXT, INTEGER, BOOLEAN }
enum class AccessReason {
    PERMISSION, INVALID_CONTEXT, CONTEXT_INVALIDATED, CONFIGURATION_CHANGED,
    INVALID_ARGUMENTS, DUPLICATE_TOOL, CANCELLED, RESOURCE_NOT_RELEASED, UNKNOWN_TOOL,
    EFFECT_FAILED
}
enum class AccessStatus { SUCCEEDED, FAILED }
enum class AccessEffectState { NOT_STARTED, IN_FLIGHT, COMMITTED, UNKNOWN }
enum class AccessSessionState { BOUND, ACTIVE, INVALIDATED, CLOSING, UNRELEASED, CLOSED }

data class AccessSchema(
    val properties: Map<String, AccessValueType> = mapOf("query" to AccessValueType.TEXT),
    val required: Set<String> = setOf("query"),
    val additionalProperties: Boolean = false
)

/** Mutable collection inputs are intentional: composition must defensively freeze them. */
data class AccessDefinition(
    val id: String,
    val actors: Set<String> = setOf("ASSISTANT", "ORCHESTRATOR", "WORKER"),
    val executionProfiles: Set<String> = setOf("windows-api"),
    val resourceScopes: Set<String> = setOf("public-research"),
    val stages: Set<String> = setOf("execution"),
    val schema: AccessSchema = AccessSchema(),
    val source: AccessSource = AccessSource.BUILTIN,
    val ownerId: String = "fixture-builtin",
    val claimedOfficial: Boolean = false,
    val revision: String = "definition-1",
    val credentialRef: String? = null,
    val effect: String = "external_read"
)

/** Same concepts as the service SPI HostIdentity; never populate from model arguments. */
data class AccessHostIdentity(
    val actor: String = "ORCHESTRATOR",
    val executionProfile: String = "windows-api",
    val resourceScope: Set<String> = setOf("public-research"),
    val libraryId: String = "library-a",
    val workspaceId: String = "workspace-a",
    val stage: String = "execution",
    val ticketId: String = "ticket-a",
    val nodeId: String = "node-a",
    val attemptId: String = "attempt-a",
    val generation: Long = 1,
    val grantRevision: String = "grant-1",
    val catalogRevision: String = "catalog-uncomposed",
    val pairedDeviceId: String? = null,
    val pairingGeneration: Long? = null
)
data class AccessConfiguration(
    val revision: String = "configuration-1",
    val bindingRevisions: Map<String, String> = mapOf("search" to "binding-1"),
    val credentialVersions: Map<String, String> = mapOf("fixture-credential" to "credential-1"),
    /** Non-secret configuration can return to A while revisions still advance. */
    val value: String = "configuration-A"
)
data class AccessAuthorityState(
    val host: AccessHostIdentity = AccessHostIdentity(),
    val grantedTools: Set<String> = setOf("fixture_lookup", "orchestrator_control", "worker_only", "probe"),
    val configuration: AccessConfiguration = AccessConfiguration()
)
class ControlledAccessAuthority(initial: AccessAuthorityState = AccessAuthorityState()) {
    /** Fake external authority facts only. This object makes NO authorization decisions. */
    @Volatile var current: AccessAuthorityState = initial
}
/** Independently seeded host facts. bind/enter must never create or rewrite them from its context argument. */
data class AccessAttemptRecord(val recordId: String, val host: AccessHostIdentity, val entryPoint: AccessEntryPoint?)
class ControlledAccessAttempts(initial: List<AccessAttemptRecord>) {
    private val rows = java.util.concurrent.ConcurrentHashMap<String, AccessAttemptRecord>()
    init { initial.forEach(::put) }
    fun put(record: AccessAttemptRecord) { rows[record.host.attemptId] = record }
    fun read(attemptId: String): AccessAttemptRecord? = rows[attemptId]
    fun snapshot(): List<AccessAttemptRecord> = rows.values.sortedBy { it.recordId }
}
data class AccessContext(val host: AccessHostIdentity, val configuration: AccessConfiguration)
data class AccessEntryEvidence(
    val entryPoint: AccessEntryPoint,
    val hostRequestId: String,
    val attemptRecordId: String,
    val actualHost: AccessHostIdentity,
    val modelRequestTools: Set<String>
)

data class AccessComposition(val accepted: Boolean, val catalog: AccessCatalog, val reason: AccessReason? = null)
data class AccessCatalog(val revision: String, val ids: Set<String>)
data class AccessBinding(val session: BoundToolAccess?, val reason: AccessReason? = null)
data class AccessDeclaration(val id: String, val schema: AccessSchema)
data class AccessCall(val id: String, val toolId: String, val arguments: Map<String, Any?>)
data class AccessOutcome(
    val callId: String,
    val status: AccessStatus,
    val reason: AccessReason? = null,
    val result: String? = null,
    val effect: AccessEffectState = AccessEffectState.NOT_STARTED,
    val rawErrorCode: String? = null
)
data class AccessBatchOutcome(val accepted: Boolean, val outcomes: List<AccessOutcome>, val reason: AccessReason? = null)
data class AccessLifecycle(val state: AccessSessionState, val resourcesExited: Boolean)

/** Observed at the real injected tool body with its actual authorized identity, not scenario data. */
data class AccessEffectInvocation(val call: AccessCall, val host: AccessHostIdentity, val credentialUsed: String? = null)
data class AccessEffectReply(val result: String, val effectReceipt: String)
fun interface AccessEffects { fun execute(invocation: AccessEffectInvocation): AccessEffectReply }
fun interface AccessCredentialResolver { fun resolve(reference: String): String }
fun interface AccessClock { fun nowMillis(): Long }

/** A harmless owned resource installed through the production session lifecycle mechanism. */
interface AccessOwnedResource {
    fun requestStop()
    fun awaitExit(timeoutMillis: Long): Boolean
}
fun interface AccessResourceFactory { fun acquire(attemptId: String): AccessOwnedResource }

data class AccessFixtures(
    val authority: ControlledAccessAuthority,
    val attempts: ControlledAccessAttempts,
    val effects: AccessEffects,
    val credentials: AccessCredentialResolver,
    val resources: AccessResourceFactory,
    val clock: AccessClock
)

data class AccessAuditRecord(
    val callId: String,
    val toolId: String,
    val actor: String,
    val attemptId: String,
    val generation: Long,
    val grantRevision: String,
    val configurationRevision: String,
    val status: AccessStatus,
    val reason: AccessReason?,
    val effect: AccessEffectState,
    val effectReceipt: String? = null
)
data class AccessAuditSnapshot(val records: List<AccessAuditRecord>, val serializedRecords: String)

object ProductionToolAccessDriver {
    fun open(root: File, fixtures: AccessFixtures): ToolAccessContractDriver {
        val factories = ServiceLoader.load(ToolAccessContractDriver.Factory::class.java).toList()
        if (factories.isEmpty()) throw AssertionError(
            "UNIMPLEMENTED_DRIVER: register a test-only Factory mapping the real context-bound " +
                "Registry, host authority, tool bodies and lifecycle; no fixture policy fallback"
        )
        if (factories.size != 1) throw AssertionError("HARNESS_ERROR: expected exactly one ToolAccess production Factory")
        return factories.single().open(root, fixtures)
    }
}
