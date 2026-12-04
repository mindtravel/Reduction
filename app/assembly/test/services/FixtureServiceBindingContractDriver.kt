package com.mindtravel.reduction.app.assembly.services


import com.mindtravel.reduction.runtime.api.services.ServiceAuditEvent as ProductionAuditEvent
import com.mindtravel.reduction.runtime.api.services.ServiceAuditSnapshot as ProductionAuditSnapshot
import com.mindtravel.reduction.runtime.api.services.ServiceBackendReply
import com.mindtravel.reduction.runtime.api.services.ServiceBindingDraft
import com.mindtravel.reduction.runtime.api.services.ServiceBindingView
import com.mindtravel.reduction.runtime.api.services.ServiceBindings
import com.mindtravel.reduction.runtime.api.services.ServiceCallerContext
import com.mindtravel.reduction.runtime.api.services.ServiceCapability
import com.mindtravel.reduction.runtime.api.services.ServiceClock
import com.mindtravel.reduction.runtime.api.services.ServiceConfigurationChange
import com.mindtravel.reduction.runtime.api.services.ServiceConfigurationResult
import com.mindtravel.reduction.runtime.api.services.ServiceConfigurationSnapshot
import com.mindtravel.reduction.runtime.api.services.ServiceCredentialReadObservation
import com.mindtravel.reduction.runtime.api.services.ServiceCredentialReadProbe
import com.mindtravel.reduction.runtime.api.services.ServiceCredentialRequirement
import com.mindtravel.reduction.runtime.api.services.ServiceEnvironment
import com.mindtravel.reduction.runtime.api.services.ServiceHostAuthority
import com.mindtravel.reduction.runtime.api.services.ServiceHostIdentity
import com.mindtravel.reduction.runtime.api.services.ServiceOutcome as ProductionOutcome
import com.mindtravel.reduction.runtime.api.services.ServiceOutcomeStatus
import com.mindtravel.reduction.runtime.api.services.ServicePrincipalKind
import com.mindtravel.reduction.runtime.api.services.ServiceProviderBackend
import com.mindtravel.reduction.runtime.api.services.ServiceProviderCall
import com.mindtravel.reduction.runtime.api.services.ServiceProviderDefinition
import com.mindtravel.reduction.runtime.api.services.ServiceRequest as ProductionRequest
import com.mindtravel.reduction.runtime.api.services.ServiceSearchHit
import com.mindtravel.reduction.runtime.api.services.ServiceSession as ProductionSession
import com.mindtravel.reduction.runtime.api.services.ServiceToolProbe
import com.mindtravel.reduction.runtime.api.services.ServiceUserIntentAction
import com.mindtravel.reduction.runtime.api.services.ServiceUserIntentLease
import java.io.File

/** Test-only ServiceLoader entry. It maps fixture data onto production ports; it holds no policy. */
class FixtureServiceBindingContractDriverFactory : ServiceBindingContractDriver.Factory {
    override fun open(root: File, fixtures: ServiceFixtures): ServiceBindingContractDriver {
        val environment = ServiceEnvironment(
            providers = fixtures.providers.map { definition ->
                ServiceProviderDefinition(
                    definition.id,
                    definition.capabilities.map { it.toProduction() }.toSet(),
                    when (definition.credentialRequirement) {
                        CredentialRequirement.NONE -> ServiceCredentialRequirement.NONE
                        CredentialRequirement.REQUIRED -> ServiceCredentialRequirement.REQUIRED
                    }
                )
            },
            backend = ServiceProviderBackend { call ->
                fixtures.backend.call(call.toContract()).toProduction()
            },
            clock = ServiceClock { fixtures.clock.nowMillis() },
            host = object : ServiceHostAuthority {
                override fun current(): ServiceHostIdentity = fixtures.host.current.toProduction()
                override fun userIntent(): ServiceUserIntentLease? =
                    fixtures.host.userIntent?.toProduction()
            },
            credentialReadProbe = ServiceCredentialReadProbe {
                fixtures.credentialReadProbe.observed(CredentialReadObservation(it.reference))
            },
            toolProbe = ServiceToolProbe { fixtures.toolProbe.execute(it) }
        )
        return ContractDriver(ProductionServiceBindings(root, environment))
    }
}

private class ContractDriver(private val production: ServiceBindings) : ServiceBindingContractDriver {
    override fun snapshot(): ConfigurationSnapshot = production.snapshot().toContract()

    override fun configure(change: ConfigurationChange): ConfigurationResult =
        production.configure(change.toProduction()).toContract()

    override fun bind(context: CallerContext): BoundServiceSession =
        ContractSession(production.bind(context.toProduction()))

    override fun audit(): AuditSnapshot = production.audit().toContract()

    override fun close() = production.close()
}

private class ContractSession(private val production: ProductionSession) : BoundServiceSession {
    override fun invoke(request: ServiceRequest): ServiceOutcome =
        production.invoke(request.toProduction()).toContract()

    override fun close() = production.close()
}

private fun ServiceKind.toProduction(): ServiceCapability = when (this) {
    ServiceKind.MODEL_ORCHESTRATOR -> ServiceCapability.MODEL_ORCHESTRATOR
    ServiceKind.SEARCH -> ServiceCapability.SEARCH
    ServiceKind.ASR -> ServiceCapability.ASR
    ServiceKind.TTS -> ServiceCapability.TTS
    ServiceKind.REALTIME -> ServiceCapability.REALTIME
}

private fun ServiceCapability.toContract(): ServiceKind = when (this) {
    ServiceCapability.MODEL_ORCHESTRATOR -> ServiceKind.MODEL_ORCHESTRATOR
    ServiceCapability.SEARCH -> ServiceKind.SEARCH
    ServiceCapability.ASR -> ServiceKind.ASR
    ServiceCapability.TTS -> ServiceKind.TTS
    ServiceCapability.REALTIME -> ServiceKind.REALTIME
}

private fun ConfigurationChange.toProduction(): ServiceConfigurationChange = when (this) {
    is ConfigurationChange.PutCredential -> ServiceConfigurationChange.PutCredential(
        reference, value, kind.toProduction(), provider, allowedEndpoint)
    is ConfigurationChange.SaveBinding -> ServiceConfigurationChange.SaveBinding(
        kind.toProduction(), value.toProduction(), expectedRevision)
    is ConfigurationChange.DisableBinding -> ServiceConfigurationChange.DisableBinding(
        kind.toProduction(), expectedRevision)
    is ConfigurationChange.ImportLegacyVoiceKey -> ServiceConfigurationChange.ImportLegacyVoiceKey(value)
    is ConfigurationChange.SwitchLibrary -> ServiceConfigurationChange.SwitchLibrary(libraryId)
}

private fun BindingDraft.toProduction(): ServiceBindingDraft =
    ServiceBindingDraft(provider, endpoint, credentialRef, enabled, model)

private fun ServiceBindingDraft.toContract(): BindingDraft =
    BindingDraft(provider, endpoint, credentialRef, enabled, model)

private fun ServiceConfigurationResult.toContract(): ConfigurationResult = ConfigurationResult(
    accepted, snapshot.toContract(),
    reason?.let {
        FailureReason.entries.single { failure -> failure.name == it.name }
    })

private fun ServiceConfigurationSnapshot.toContract(): ConfigurationSnapshot = ConfigurationSnapshot(
    libraryId,
    revision,
    bindingRevisions.mapKeys { it.key.toContract() },
    bindings.mapKeys { it.key.toContract() }.mapValues { BindingView(it.value.value.toContract(), it.value.revision) },
    modelRoleRevisions,
    legacyVoiceKeyPresent
)

private fun CallerContext.toProduction(): ServiceCallerContext = when (this) {
    is CallerContext.ToolAccess -> ServiceCallerContext.ToolAccess(host.toProduction(), configuration.toProduction())
    is CallerContext.UserIntent -> ServiceCallerContext.UserIntent(lease.toProduction(), configuration.toProduction())
}

private fun ConfigurationSnapshot.toProduction(): ServiceConfigurationSnapshot = ServiceConfigurationSnapshot(
    libraryId,
    revision,
    bindingRevisions.mapKeys { it.key.toProduction() },
    bindings.mapKeys { it.key.toProduction() }.mapValues {
        ServiceBindingView(it.value.value.toProduction(), it.value.revision)
    },
    modelRoleRevisions,
    legacyVoiceKeyPresent
)

private fun HostIdentity.toProduction(): ServiceHostIdentity = ServiceHostIdentity(
    actor, executionProfile, resourceScope, libraryId, workspaceId, stage,
    attemptId, generation, grantRevision, catalogRevision)

private fun UserIntentLease.toProduction(): ServiceUserIntentLease = ServiceUserIntentLease(
    id,
    when (action) {
        UserIntentAction.RECORD_FOR_ASR -> ServiceUserIntentAction.RECORD_FOR_ASR
        UserIntentAction.PREVIEW_TTS -> ServiceUserIntentAction.PREVIEW_TTS
    },
    generation,
    libraryId,
    hostId
)

private fun ServiceRequest.toProduction(): ProductionRequest = when (this) {
    is ServiceRequest.Call -> ProductionRequest.Call(kind.toProduction(), input, requestId)
    is ServiceRequest.RealtimeTool -> ProductionRequest.RealtimeTool(
        eventEpoch, callId, argumentsJson, requestId, toolId)
}

private fun ProductionOutcome.toContract(): ServiceOutcome = ServiceOutcome(
    when (status) {
        ServiceOutcomeStatus.SUCCEEDED -> OutcomeStatus.SUCCEEDED
        ServiceOutcomeStatus.FAILED -> OutcomeStatus.FAILED
    },
    requestId,
    text,
    reason?.let { FailureReason.entries.single { failure -> failure.name == it.name } },
    errorCode,
    resultCount
)

private fun ServiceProviderCall.toContract(): ProviderCall = ProviderCall(
    capability.toContract(), provider, endpoint, credentialUsed, input, requestId)

private fun BackendReply.toProduction(): ServiceBackendReply = ServiceBackendReply(
    statusCode, text, searchResults.map { ServiceSearchHit(it.title, it.url, it.summary) })

private fun ProductionAuditSnapshot.toContract(): AuditSnapshot = AuditSnapshot(
    events.map { it.toContract() },
    serializedRecords
)

private fun ProductionAuditEvent.toContract(): ServiceAuditEvent = ServiceAuditEvent(
    requestId,
    capability.toContract(),
    provider,
    bindingRevision,
    query,
    when (status) {
        ServiceOutcomeStatus.SUCCEEDED -> OutcomeStatus.SUCCEEDED
        ServiceOutcomeStatus.FAILED -> OutcomeStatus.FAILED
    },
    errorCode,
    resultCount,
    startedAtMillis,
    completedAtMillis,
    when (principalKind) {
        ServicePrincipalKind.TOOL_ACCESS -> PrincipalKind.TOOL_ACCESS
        ServicePrincipalKind.USER_INTENT -> PrincipalKind.USER_INTENT
    },
    actor,
    intentLeaseId,
    attemptId,
    libraryId,
    grantRevision,
    configurationRevision,
    digestMaterial,
    contentDigest
)
