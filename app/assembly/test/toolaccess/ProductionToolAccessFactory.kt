package com.mindtravel.reduction.app.assembly.toolaccess


import com.mindtravel.reduction.app.assembly.tools.ToolAccessRegistry
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessAuthority
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessCall
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessConfiguration
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessContext
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessHost
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessOutcome
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessReason
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessSession
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessStatus
import com.mindtravel.reduction.runtime.api.toolaccess.ToolActor
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAttemptRecord
import com.mindtravel.reduction.runtime.api.toolaccess.ToolClock
import com.mindtravel.reduction.runtime.api.toolaccess.ToolCredentialResolver
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectReply
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectState
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffects
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEntryPoint
import com.mindtravel.reduction.runtime.api.toolaccess.ToolManifest
import com.mindtravel.reduction.runtime.api.toolaccess.ToolOwnedResource
import com.mindtravel.reduction.runtime.api.toolaccess.ToolResourceFactory
import com.mindtravel.reduction.runtime.api.toolaccess.ToolSessionState
import com.mindtravel.reduction.runtime.api.toolaccess.ToolSource
import java.io.File

/** Thin adapter: maps contract fixture facts to the production context-bound registry. */
class ProductionToolAccessFactory : ToolAccessContractDriver.Factory {
    override fun open(tempRoot: File, fixtures: AccessFixtures): ToolAccessContractDriver =
        SutDriver(tempRoot, fixtures)
}

private class SutDriver(
    @Suppress("UNUSED_PARAMETER") private val root: File,
    private val fixtures: AccessFixtures
) : ToolAccessContractDriver {
    private val authority = object : ToolAccessAuthority {
        override fun host(): ToolAccessHost = fixtures.authority.current.host.toTool()
        override fun attempt(attemptId: String): ToolAttemptRecord? =
            fixtures.attempts.read(attemptId)?.let { ToolAttemptRecord(it.recordId, it.host.toTool(), it.entryPoint?.toTool()) }
        override fun configuration(): ToolAccessConfiguration = fixtures.authority.current.configuration.toTool()
        override fun grantedTools(): Set<String> = fixtures.authority.current.grantedTools.toSet()
    }
    private val sut = ToolAccessRegistry(
        authority,
        ToolEffects { invocation ->
            val reply = fixtures.effects.execute(AccessEffectInvocation(
                AccessCall(invocation.call.id, invocation.call.toolId, invocation.call.arguments),
                invocation.host.toFixture(), invocation.credentialUsed))
            ToolEffectReply(reply.result, reply.effectReceipt)
        },
        ToolCredentialResolver { reference -> fixtures.credentials.resolve(reference) },
        ToolResourceFactory { attemptId ->
            val resource = fixtures.resources.acquire(attemptId)
            object : ToolOwnedResource {
                override fun requestStop() = resource.requestStop()
                override fun awaitExit(timeoutMillis: Long): Boolean = resource.awaitExit(timeoutMillis)
            }
        },
        ToolClock { fixtures.clock.nowMillis() }
    )

    override fun compose(definitions: List<AccessDefinition>): AccessComposition {
        val result = sut.compose(definitions.map { it.toTool() })
        return AccessComposition(result.accepted, AccessCatalog(result.catalog.revision, result.catalog.ids),
            result.reason?.toFixture())
    }

    override fun catalog(): AccessCatalog {
        val catalog = sut.catalog()
        return AccessCatalog(catalog.revision, catalog.ids)
    }

    override fun bind(context: AccessContext): AccessBinding {
        if (!context.host.validActor()) return AccessBinding(null, AccessReason.INVALID_CONTEXT)
        return sut.bind(context.toTool()).let { AccessBinding(it.session?.let(::Session), it.reason?.toFixture()) }
    }

    override fun enter(entryPoint: AccessEntryPoint, context: AccessContext): AccessBinding {
        if (!context.host.validActor()) return AccessBinding(null, AccessReason.INVALID_CONTEXT)
        val result = sut.enter(entryPoint.toTool(), context.toTool())
        if (result.reason == ToolAccessReason.UNIMPLEMENTED_ENTRYPOINT)
            throw AssertionError("UNIMPLEMENTED_ENTRYPOINT: wire the real host entry before accepting case04/10")
        return AccessBinding(result.session?.let(::Session), result.reason?.toFixture())
    }

    override fun entryEvidence(): List<AccessEntryEvidence> = sut.entryEvidence().map {
        AccessEntryEvidence(it.entryPoint.toFixture(), it.hostRequestId, it.attemptRecordId,
            it.actualHost.toFixture(), it.modelRequestTools)
    }

    override fun audit(): AccessAuditSnapshot {
        val audit = sut.audit()
        return AccessAuditSnapshot(audit.records.map {
            AccessAuditRecord(it.callId, it.toolId, it.actor.name, it.attemptId, it.generation,
                it.grantRevision, it.configurationRevision, it.status.toFixture(), it.reason?.toFixture(),
                it.effect.toFixture(), it.effectReceipt)
        }, audit.serializedRecords)
    }

    override fun close() {}

    private inner class Session(private val delegate: ToolAccessSession) : BoundToolAccess {
        override fun declarations(): List<AccessDeclaration> = delegate.declarations().map {
            AccessDeclaration(it.id, it.spec.toFixtureSchema())
        }
        override fun invoke(call: AccessCall): AccessOutcome = delegate.invoke(call.toTool()).toFixture()
        override fun invokeBatch(calls: List<AccessCall>): AccessBatchOutcome {
            val result = delegate.invokeBatch(calls.map { it.toTool() })
            return AccessBatchOutcome(result.accepted, result.outcomes.map { it.toFixture() },
                result.reason?.toFixture())
        }
        override fun cachedHandle(toolId: String): AccessToolHandle =
            AccessToolHandle { call -> delegate.cachedHandle(toolId)(call.toTool()).toFixture() }
        override fun cancel() = delegate.cancel()
        override fun lifecycle(): AccessLifecycle =
            delegate.lifecycle().let { AccessLifecycle(it.state.toFixture(), it.resourcesExited) }
        override fun close() = delegate.close()
    }
}

private fun AccessHostIdentity.validActor() = ToolActor.entries.any { it.name == actor }

private fun AccessHostIdentity.toTool() = ToolAccessHost(
    actor = ToolActor.valueOf(actor), executionProfile = executionProfile,
    resourceScope = resourceScope.toSet(), libraryId = libraryId, workspaceId = workspaceId,
    stage = stage, ticketId = ticketId, nodeId = nodeId, attemptId = attemptId,
    generation = generation, grantRevision = grantRevision, catalogRevision = catalogRevision,
    pairedDeviceId = pairedDeviceId, pairingGeneration = pairingGeneration)

private fun ToolAccessHost.toFixture() = AccessHostIdentity(
    actor = actor.name, executionProfile = executionProfile, resourceScope = resourceScope.toSet(),
    libraryId = libraryId, workspaceId = workspaceId, stage = stage, ticketId = ticketId,
    nodeId = nodeId, attemptId = attemptId, generation = generation, grantRevision = grantRevision,
    catalogRevision = catalogRevision, pairedDeviceId = pairedDeviceId,
    pairingGeneration = pairingGeneration)

private fun AccessConfiguration.toTool() = ToolAccessConfiguration(
    revision = revision, bindingRevisions = bindingRevisions.toMap(),
    credentialVersions = credentialVersions.toMap(), value = value)

private fun AccessContext.toTool() = ToolAccessContext(host.toTool(), configuration.toTool())

private fun AccessDefinition.toTool(): ToolManifest {
    return ToolManifest(
        id = id, spec = schema.toSpec(id), actors = actors.map { ToolActor.valueOf(it) }.toSet(),
        executionProfiles = executionProfiles.toSet(), resourceScopes = resourceScopes.toSet(),
        stages = stages.toSet(), source = source.toTool(), ownerId = ownerId, revision = revision,
        credentialRef = credentialRef, effect = effect)
}

private fun AccessSchema.toSpec(id: String): com.mindtravel.reduction.runtime.api.model.ToolSpec {
    val props = org.json.JSONObject()
    properties.forEach { (name, value) ->
        props.put(name, org.json.JSONObject().put("type", when (value) {
            AccessValueType.TEXT -> "string"
            AccessValueType.INTEGER -> "integer"
            AccessValueType.BOOLEAN -> "boolean"
        }))
    }
    val parameters = org.json.JSONObject().put("type", "object").put("properties", props)
        .put("additionalProperties", additionalProperties)
    if (required.isNotEmpty()) parameters.put("required", org.json.JSONArray(required.toList()))
    return com.mindtravel.reduction.runtime.api.model.ToolSpec.fromDeclaration(org.json.JSONObject().put("type", "function")
        .put("function", org.json.JSONObject().put("name", id).put("parameters", parameters)))
}

private fun com.mindtravel.reduction.runtime.api.model.ToolSpec.toFixtureSchema(): AccessSchema {
    val parameters = toJson().getJSONObject("function").getJSONObject("parameters")
    val props = parameters.optJSONObject("properties") ?: org.json.JSONObject()
    val properties = props.keys().asSequence().associateWith { name ->
        when (props.getJSONObject(name).optString("type")) {
            "integer" -> AccessValueType.INTEGER
            "boolean" -> AccessValueType.BOOLEAN
            else -> AccessValueType.TEXT
        }
    }
    val required = parameters.optJSONArray("required")?.let { array ->
        (0 until array.length()).mapTo(mutableSetOf()) { array.getString(it) }
    } ?: emptySet()
    return AccessSchema(properties, required, parameters.optBoolean("additionalProperties", false))
}

private fun AccessSource.toTool() = when (this) {
    AccessSource.BUILTIN -> ToolSource.BUILTIN
    AccessSource.NATIVE -> ToolSource.NATIVE
    AccessSource.PACKAGE -> ToolSource.PACKAGE
    AccessSource.MATERIAL -> ToolSource.MATERIAL
    AccessSource.CARD -> ToolSource.CARD
    AccessSource.MANAGEMENT -> ToolSource.MANAGEMENT
    AccessSource.STAGE -> ToolSource.STAGE
}

private fun AccessCall.toTool() = ToolAccessCall(id, toolId, arguments)
private fun ToolAccessOutcome.toFixture() = AccessOutcome(callId, status.toFixture(), reason?.toFixture(),
    result, effect.toFixture(), rawErrorCode)

private fun ToolAccessStatus.toFixture() = when (this) {
    ToolAccessStatus.SUCCEEDED -> AccessStatus.SUCCEEDED
    ToolAccessStatus.FAILED -> AccessStatus.FAILED
}
private fun ToolEffectState.toFixture() = when (this) {
    ToolEffectState.NOT_STARTED -> AccessEffectState.NOT_STARTED
    ToolEffectState.IN_FLIGHT -> AccessEffectState.IN_FLIGHT
    ToolEffectState.COMMITTED -> AccessEffectState.COMMITTED
    ToolEffectState.UNKNOWN -> AccessEffectState.UNKNOWN
}
private fun ToolAccessReason.toFixture() = when (this) {
    ToolAccessReason.PERMISSION -> AccessReason.PERMISSION
    ToolAccessReason.INVALID_CONTEXT -> AccessReason.INVALID_CONTEXT
    ToolAccessReason.CONTEXT_INVALIDATED -> AccessReason.CONTEXT_INVALIDATED
    ToolAccessReason.CONFIGURATION_CHANGED -> AccessReason.CONFIGURATION_CHANGED
    ToolAccessReason.INVALID_ARGUMENTS -> AccessReason.INVALID_ARGUMENTS
    ToolAccessReason.DUPLICATE_TOOL -> AccessReason.DUPLICATE_TOOL
    ToolAccessReason.CANCELLED -> AccessReason.CANCELLED
    ToolAccessReason.RESOURCE_NOT_RELEASED -> AccessReason.RESOURCE_NOT_RELEASED
    ToolAccessReason.UNKNOWN_TOOL -> AccessReason.UNKNOWN_TOOL
    ToolAccessReason.EFFECT_FAILED -> AccessReason.INVALID_ARGUMENTS
    ToolAccessReason.UNIMPLEMENTED_ENTRYPOINT -> AccessReason.INVALID_CONTEXT
}
private fun AccessEntryPoint.toTool() = when (this) {
    AccessEntryPoint.ORCHESTRATOR_STAGE -> ToolEntryPoint.ORCHESTRATOR_STAGE
    AccessEntryPoint.ORCHESTRATOR_NODE -> ToolEntryPoint.ORCHESTRATOR_NODE
    AccessEntryPoint.WORKER_NODE -> ToolEntryPoint.WORKER_NODE
    AccessEntryPoint.PAIRED_CONSULT -> ToolEntryPoint.PAIRED_CONSULT
}
private fun ToolEntryPoint.toFixture() = when (this) {
    ToolEntryPoint.ORCHESTRATOR_STAGE -> AccessEntryPoint.ORCHESTRATOR_STAGE
    ToolEntryPoint.ORCHESTRATOR_NODE -> AccessEntryPoint.ORCHESTRATOR_NODE
    ToolEntryPoint.WORKER_NODE -> AccessEntryPoint.WORKER_NODE
    ToolEntryPoint.PAIRED_CONSULT -> AccessEntryPoint.PAIRED_CONSULT
}
private fun ToolSessionState.toFixture() = when (this) {
    ToolSessionState.BOUND -> AccessSessionState.BOUND
    ToolSessionState.ACTIVE -> AccessSessionState.ACTIVE
    ToolSessionState.INVALIDATED -> AccessSessionState.INVALIDATED
    ToolSessionState.CLOSING -> AccessSessionState.CLOSING
    ToolSessionState.UNRELEASED -> AccessSessionState.UNRELEASED
    ToolSessionState.CLOSED -> AccessSessionState.CLOSED
}
