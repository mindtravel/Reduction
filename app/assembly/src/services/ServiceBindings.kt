package com.mindtravel.reduction.app.assembly.services

import com.mindtravel.reduction.runtime.api.services.ServiceAuditEvent
import com.mindtravel.reduction.runtime.api.services.ServiceAuditSnapshot
import com.mindtravel.reduction.runtime.api.services.ServiceBindingDraft
import com.mindtravel.reduction.runtime.api.services.ServiceBindingView
import com.mindtravel.reduction.runtime.api.services.ServiceBindings
import com.mindtravel.reduction.runtime.api.services.ServiceBindingsFactory
import com.mindtravel.reduction.runtime.api.services.ServiceCallerContext
import com.mindtravel.reduction.runtime.api.services.ServiceCapability
import com.mindtravel.reduction.runtime.api.services.ServiceConfigurationChange
import com.mindtravel.reduction.runtime.api.services.ServiceConfigurationResult
import com.mindtravel.reduction.runtime.api.services.ServiceConfigurationSnapshot
import com.mindtravel.reduction.runtime.api.services.ServiceCredentialReadObservation
import com.mindtravel.reduction.runtime.api.services.ServiceCredentialRequirement
import com.mindtravel.reduction.runtime.api.services.ServiceEnvironment
import com.mindtravel.reduction.runtime.api.services.ServiceFailureReason
import com.mindtravel.reduction.runtime.api.services.ServiceHostIdentity
import com.mindtravel.reduction.runtime.api.services.ServiceOutcome
import com.mindtravel.reduction.runtime.api.services.ServiceOutcomeStatus
import com.mindtravel.reduction.runtime.api.services.ServicePrincipalKind
import com.mindtravel.reduction.runtime.api.services.ServiceProviderCall
import com.mindtravel.reduction.runtime.api.services.ServiceProviderDefinition
import com.mindtravel.reduction.runtime.api.services.ServiceRequest
import com.mindtravel.reduction.runtime.api.services.ServiceSearchHit
import com.mindtravel.reduction.runtime.api.services.ServiceSession
import com.mindtravel.reduction.runtime.api.services.ServiceUserIntentAction
import com.mindtravel.reduction.runtime.api.services.ServiceUserIntentLease

import com.mindtravel.reduction.runtime.api.capability.CapabilityActor
import com.mindtravel.reduction.runtime.api.capability.CapabilityContext
import com.mindtravel.reduction.runtime.api.capability.CapabilityId
import com.mindtravel.reduction.runtime.api.capability.CapabilityPhase
import com.mindtravel.reduction.runtime.permissions.CapabilityAccess
import com.mindtravel.reduction.runtime.api.search.SearchRequest
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Production service binding/session layer.
 *
 * Configuration is split per library. Each capability owns an independent binding, endpoint and
 * credential revision; revisions are monotonic so A-B-A can never resurrect an old lease. A bound
 * session freezes the host attempt, library and per-capability binding revisions and rechecks them
 * immediately before and immediately after the injected provider transport call.
 *
 * Authorization reuses the existing [CapabilityAccess] role/phase boundary rather than inventing a
 * second permission table. Provider/endpoint/credential isolation and audit remain here.
 */
class ProductionServiceBindings(
    root: File,
    environment: ServiceEnvironment
) : ServiceBindings {
    private val lock = Any()
    private val auditFile = File(root, "service-audit.jsonl")
    private val providers = environment.providers.associateBy { it.id }
    private val backend = environment.backend
    private val clock = environment.clock
    private val authority = environment.host
    private val credentialReadProbe = environment.credentialReadProbe
    private val toolProbe = environment.toolProbe
    private val access = CapabilityAccess()
    private val libraries = linkedMapOf<String, LibraryState>()
    private var currentLibrary = authority.current().libraryId
    private val auditEvents = mutableListOf<ServiceAuditEvent>()

    init {
        require(providers.size == environment.providers.size) { "重复的服务提供方" }
        auditFile.parentFile?.mkdirs()
        stateFor(currentLibrary)
    }

    override fun snapshot(): ServiceConfigurationSnapshot = synchronized(lock) {
        snapshotOf(stateFor(currentLibrary), currentLibrary)
    }

    override fun configure(change: ServiceConfigurationChange): ServiceConfigurationResult = synchronized(lock) {
        val state = stateFor(currentLibrary)
        when (change) {
            is ServiceConfigurationChange.PutCredential -> {
                val previous = state.credentials[change.reference]
                state.credentials[change.reference] = StoredCredential(
                    change.value, change.capability, change.provider, change.allowedEndpoint,
                    (previous?.revision ?: 0) + 1
                )
                // Rotating the same reference is a new epoch even when the secret bytes match again.
                state.bindingEpoch[change.capability] = (state.bindingEpoch[change.capability] ?: 1) + 1
                state.configRevision += 1
                accepted(state)
            }

            is ServiceConfigurationChange.SaveBinding -> {
                if (change.expectedRevision != bindingRevision(state, change.capability))
                    return@synchronized rejected(state, ServiceFailureReason.REVISION_CONFLICT)
                val draft = change.value
                val provider = providers[draft.provider]
                    ?: return@synchronized rejected(state, ServiceFailureReason.UNSUPPORTED_CAPABILITY)
                if (change.capability !in provider.capabilities)
                    return@synchronized rejected(state, ServiceFailureReason.UNSUPPORTED_CAPABILITY)
                if (draft.enabled && provider.credentialRequirement == ServiceCredentialRequirement.REQUIRED) {
                    val reference = draft.credentialRef
                        ?: return@synchronized rejected(state, ServiceFailureReason.MISSING_CREDENTIAL)
                    val credential = state.credentials[reference]
                        ?: return@synchronized rejected(state, ServiceFailureReason.MISSING_CREDENTIAL)
                    if (credential.capability != change.capability ||
                        credential.provider != draft.provider ||
                        credential.endpoint != draft.endpoint)
                        return@synchronized rejected(state, ServiceFailureReason.MISSING_CREDENTIAL)
                }
                val previous = state.bindings[change.capability]
                state.bindings[change.capability] = StoredBinding(draft, (previous?.revision ?: 0) + 1)
                state.bindingEpoch[change.capability] = (state.bindingEpoch[change.capability] ?: 1) + 1
                state.configRevision += 1
                accepted(state)
            }

            is ServiceConfigurationChange.DisableBinding -> {
                if (change.expectedRevision != bindingRevision(state, change.capability))
                    return@synchronized rejected(state, ServiceFailureReason.REVISION_CONFLICT)
                val existing = state.bindings[change.capability]
                    ?: return@synchronized rejected(state, ServiceFailureReason.NOT_CONFIGURED)
                state.bindings[change.capability] = existing.copy(
                    value = existing.value.copy(enabled = false), revision = existing.revision + 1)
                state.bindingEpoch[change.capability] = (state.bindingEpoch[change.capability] ?: 1) + 1
                state.configRevision += 1
                accepted(state)
            }

            is ServiceConfigurationChange.ImportLegacyVoiceKey -> {
                // Preserve compatibility metadata; never turn it into a search/model/realtime key.
                state.legacyVoiceKeyPresent = true
                state.configRevision += 1
                accepted(state)
            }

            is ServiceConfigurationChange.SwitchLibrary -> {
                currentLibrary = change.libraryId
                val next = stateFor(change.libraryId)
                accepted(next)
            }
        }
    }

    override fun bind(context: ServiceCallerContext): ServiceSession {
        val boundLibrary = context.configuration.libraryId
        synchronized(lock) { stateFor(boundLibrary) }
        return Session(context)
    }

    override fun audit(): ServiceAuditSnapshot = synchronized(lock) {
        val serialized = if (auditFile.isFile) auditFile.readText(Charsets.UTF_8) else ""
        ServiceAuditSnapshot(auditEvents.toList(), serialized)
    }

    override fun close() = Unit

    private fun accepted(state: LibraryState) =
        ServiceConfigurationResult(true, snapshotOf(state, currentLibrary), null)

    private fun rejected(state: LibraryState, reason: ServiceFailureReason) =
        ServiceConfigurationResult(false, snapshotOf(state, currentLibrary), reason)

    private fun stateFor(libraryId: String): LibraryState =
        libraries.getOrPut(libraryId) { LibraryState() }

    private fun snapshotOf(state: LibraryState, libraryId: String): ServiceConfigurationSnapshot {
        val revisions = ServiceCapability.entries.associateWith { bindingRevision(state, it) }
        val views = state.bindings.mapValues { (capability, stored) ->
            ServiceBindingView(stored.value, revisions.getValue(capability))
        }
        return ServiceConfigurationSnapshot(libraryId, "config-${state.configRevision}", revisions, views,
            state.modelRoleRevisions.toMap(), state.legacyVoiceKeyPresent)
    }

    private fun bindingRevision(state: LibraryState, capability: ServiceCapability): String =
        "binding-${capability.id}-${state.bindingEpoch[capability] ?: 1}"

    private fun toolAccessAllowed(host: ServiceHostIdentity): Boolean {
        val actor = when (host.actor.lowercase()) {
            "assistant" -> CapabilityActor.ASSISTANT
            "orchestrator" -> CapabilityActor.ORCHESTRATOR
            "worker" -> CapabilityActor.WORKER
            "windowsapiworker" -> CapabilityActor.WINDOWS_API_STAFF
            "windowscodexworker" -> CapabilityActor.WINDOWS_CODEX_STAFF
            "personal" -> CapabilityActor.PERSONAL
            else -> return false
        }
        val phase = when (host.stage.lowercase()) {
            "plan" -> CapabilityPhase.PLAN
            "supervise" -> CapabilityPhase.SUPERVISE
            "report" -> CapabilityPhase.REPORT
            "execution", "execute" -> CapabilityPhase.EXECUTE
            "consult" -> CapabilityPhase.CONSULT
            "assistant" -> CapabilityPhase.ASSISTANT
            else -> CapabilityPhase.NONE
        }
        val context = CapabilityContext(CapabilityId.WEB_SEARCH, actor, phase, host.workspaceId,
            host.attemptId, host.executionProfile, host.grantRevision, host.libraryId)
        return access.evaluate(context, emptySet()).allowed
    }

    private fun leaseAllows(capability: ServiceCapability, lease: ServiceUserIntentLease): Boolean =
        when (capability) {
            ServiceCapability.ASR -> lease.action == ServiceUserIntentAction.RECORD_FOR_ASR
            ServiceCapability.TTS -> lease.action == ServiceUserIntentAction.PREVIEW_TTS
            else -> false
        }

    private fun normalizeInput(capability: ServiceCapability, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (capability == ServiceCapability.SEARCH) {
            return runCatching { SearchRequest(trimmed, 5); trimmed }.getOrNull()
        }
        return trimmed
    }

    private fun redact(text: String, secret: String?): String =
        if (secret.isNullOrBlank()) text else text.replace(secret, "[redacted]")

    private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun searchDigest(query: String, provider: String, endpoint: String,
                             results: List<ServiceSearchHit>): String = buildString {
        append("kind=search\n")
        append("query=").append(query).append('\n')
        append("provider=").append(provider).append('\n')
        append("endpoint=").append(endpoint).append('\n')
        results.forEach { hit ->
            append("result=").append(hit.title).append('|').append(hit.url).append('|')
                .append(hit.summary).append('\n')
        }
    }

    private fun textDigest(capability: ServiceCapability, call: ServiceProviderCall, text: String): String =
        buildString {
            append("kind=").append(capability.id).append('\n')
            append("provider=").append(call.provider).append('\n')
            append("endpoint=").append(call.endpoint).append('\n')
            append("text=").append(text).append('\n')
        }

    private fun record(event: ServiceAuditEvent) {
        auditEvents += event
        auditFile.appendText(event.toJson().toString() + "\n", Charsets.UTF_8)
    }

    private fun failed(requestId: String, reason: ServiceFailureReason): ServiceOutcome =
        ServiceOutcome(ServiceOutcomeStatus.FAILED, requestId, reason.name.lowercase(),
            reason, reason.name.lowercase(), null)

    private inner class Session(private val context: ServiceCallerContext) : ServiceSession {
        private val configuration = context.configuration
        private val boundLibrary = configuration.libraryId
        private val boundRevisions = configuration.bindingRevisions.toMap()
        private val boundConfigurationRevision = configuration.revision
        private val boundHost = (context as? ServiceCallerContext.ToolAccess)?.host
        private val boundLease = (context as? ServiceCallerContext.UserIntent)?.lease

        @Volatile private var closed = false

        override fun invoke(request: ServiceRequest): ServiceOutcome = when (request) {
            is ServiceRequest.Call -> invokeCall(request)
            is ServiceRequest.RealtimeTool -> invokeRealtimeTool(request)
        }

        override fun close() {
            closed = true
        }

        private fun invokeCall(request: ServiceRequest.Call): ServiceOutcome {
            val capability = request.capability
            val prepared = synchronized(lock) { prepareCall(request) }
            if (prepared.failure != null) return failed(request.requestId, prepared.failure)

            val secret = prepared.secret
            prepared.credentialReference?.let {
                credentialReadProbe.observed(ServiceCredentialReadObservation(it))
            }
            val started = clock.nowMillis()
            val providerCall = ServiceProviderCall(capability, prepared.provider!!.id,
                prepared.binding!!.endpoint, secret, prepared.input!!, request.requestId)
            val reply = try {
                backend.call(providerCall)
            } catch (_: Throwable) {
                val completed = clock.nowMillis()
                val reason = invalidAfterCall(capability) ?: ServiceFailureReason.PROVIDER_AUTH
                recordFailure(request, prepared, started, completed, reason, "provider_exception")
                return failed(request.requestId, reason)
            }
            val completed = clock.nowMillis()

            val invalid = synchronized(lock) { invalidAfterCall(capability) }
            if (invalid != null) {
                recordFailure(request, prepared, started, completed, invalid, invalid.name.lowercase())
                return failed(request.requestId, invalid)
            }

            val safeText = redact(reply.text, secret)
            return if (reply.statusCode in 200..299) {
                val search = capability == ServiceCapability.SEARCH
                val count = if (search) reply.searchResults.size else null
                val material = if (search) searchDigest(prepared.input, providerCall.provider,
                    providerCall.endpoint, reply.searchResults)
                else textDigest(capability, providerCall, safeText)
                record(event(request, prepared, started, completed, ServiceOutcomeStatus.SUCCEEDED,
                    null, count, material))
                ServiceOutcome(ServiceOutcomeStatus.SUCCEEDED, request.requestId, safeText,
                    null, null, count)
            } else {
                val reason = ServiceFailureReason.PROVIDER_AUTH
                recordFailure(request, prepared, started, completed, reason, "provider_auth", safeText)
                ServiceOutcome(ServiceOutcomeStatus.FAILED, request.requestId, safeText,
                    reason, "provider_auth", null)
            }
        }

        private fun invokeRealtimeTool(request: ServiceRequest.RealtimeTool): ServiceOutcome {
            val failure = synchronized(lock) {
                if (closed) return@synchronized ServiceFailureReason.CANCELLED
                val state = stateFor(currentLibrary)
                if (currentLibrary != boundLibrary) return@synchronized ServiceFailureReason.CONTEXT_INVALIDATED
                val host = authority.current()
                if (boundHost == null || host != boundHost)
                    return@synchronized ServiceFailureReason.CONTEXT_INVALIDATED
                if (bindingRevision(state, ServiceCapability.REALTIME) !=
                    boundRevisions[ServiceCapability.REALTIME])
                    return@synchronized ServiceFailureReason.CONTEXT_INVALIDATED
                if (request.eventEpoch != host.generation)
                    return@synchronized ServiceFailureReason.CONTEXT_INVALIDATED
                if (!toolAccessAllowed(host)) return@synchronized ServiceFailureReason.PERMISSION
                val binding = state.bindings[ServiceCapability.REALTIME]
                    ?: return@synchronized ServiceFailureReason.NOT_CONFIGURED
                if (!binding.value.enabled) return@synchronized ServiceFailureReason.NOT_CONFIGURED
                val provider = providers[binding.value.provider]
                    ?: return@synchronized ServiceFailureReason.UNSUPPORTED_CAPABILITY
                if (ServiceCapability.REALTIME !in provider.capabilities)
                    return@synchronized ServiceFailureReason.UNSUPPORTED_CAPABILITY
                if (provider.credentialRequirement == ServiceCredentialRequirement.REQUIRED) {
                    val reference = binding.value.credentialRef
                        ?: return@synchronized ServiceFailureReason.MISSING_CREDENTIAL
                    val credential = state.credentials[reference]
                        ?: return@synchronized ServiceFailureReason.MISSING_CREDENTIAL
                    if (credential.capability != ServiceCapability.REALTIME)
                        return@synchronized ServiceFailureReason.MISSING_CREDENTIAL
                }
                null
            }
            if (failure != null) return failed(request.requestId, failure)
            val result = try {
                toolProbe.execute(request.argumentsJson)
            } catch (_: Throwable) {
                return ServiceOutcome(ServiceOutcomeStatus.FAILED, request.requestId,
                    "tool_failed", ServiceFailureReason.INVALID_ARGUMENTS, "tool_failed", null)
            }
            return ServiceOutcome(ServiceOutcomeStatus.SUCCEEDED, request.requestId, result,
                null, null, null)
        }

        private fun prepareCall(request: ServiceRequest.Call): Prepared {
            if (closed) return Prepared(failure = ServiceFailureReason.CANCELLED)
            val state = stateFor(currentLibrary)
            if (currentLibrary != boundLibrary)
                return Prepared(failure = ServiceFailureReason.CONTEXT_INVALIDATED)
            val capability = request.capability
            if (bindingRevision(state, capability) != boundRevisions[capability])
                return Prepared(failure = ServiceFailureReason.CONTEXT_INVALIDATED)

            when (context) {
                is ServiceCallerContext.ToolAccess -> {
                    val host = authority.current()
                    if (host != boundHost)
                        return Prepared(failure = ServiceFailureReason.CONTEXT_INVALIDATED)
                    if (!toolAccessAllowed(host))
                        return Prepared(failure = ServiceFailureReason.PERMISSION)
                }
                is ServiceCallerContext.UserIntent -> {
                    val lease = authority.userIntent()
                    if (lease == null || lease != boundLease)
                        return Prepared(failure = ServiceFailureReason.CONTEXT_INVALIDATED)
                    if (!leaseAllows(capability, lease))
                        return Prepared(failure = ServiceFailureReason.PERMISSION)
                }
            }

            val binding = state.bindings[capability]
                ?: return Prepared(failure = ServiceFailureReason.NOT_CONFIGURED)
            if (!binding.value.enabled)
                return Prepared(failure = ServiceFailureReason.NOT_CONFIGURED)
            val provider = providers[binding.value.provider]
                ?: return Prepared(failure = ServiceFailureReason.UNSUPPORTED_CAPABILITY)
            if (capability !in provider.capabilities)
                return Prepared(failure = ServiceFailureReason.UNSUPPORTED_CAPABILITY)

            val input = normalizeInput(capability, request.input)
                ?: return Prepared(failure = ServiceFailureReason.INVALID_ARGUMENTS)

            var secret: String? = null
            var reference: String? = null
            if (provider.credentialRequirement == ServiceCredentialRequirement.REQUIRED) {
                reference = binding.value.credentialRef
                    ?: return Prepared(failure = ServiceFailureReason.MISSING_CREDENTIAL)
                val credential = state.credentials[reference]
                    ?: return Prepared(failure = ServiceFailureReason.MISSING_CREDENTIAL)
                if (credential.capability != capability ||
                    credential.provider != binding.value.provider ||
                    credential.endpoint != binding.value.endpoint)
                    return Prepared(failure = ServiceFailureReason.MISSING_CREDENTIAL)
                secret = credential.value
            }
            return Prepared(failure = null, provider = provider, binding = binding.value,
                bindingRevision = bindingRevision(state, capability), input = input,
                secret = secret, credentialReference = reference)
        }

        private fun invalidAfterCall(capability: ServiceCapability): ServiceFailureReason? {
            if (closed) return ServiceFailureReason.CANCELLED
            if (currentLibrary != boundLibrary) return ServiceFailureReason.CONTEXT_INVALIDATED
            val state = stateFor(currentLibrary)
            if (bindingRevision(state, capability) != boundRevisions[capability])
                return ServiceFailureReason.CONTEXT_INVALIDATED
            return when (context) {
                is ServiceCallerContext.ToolAccess ->
                    if (authority.current() != boundHost) ServiceFailureReason.CONTEXT_INVALIDATED else null
                is ServiceCallerContext.UserIntent ->
                    if (boundLease == null || authority.userIntent() != boundLease)
                        ServiceFailureReason.CONTEXT_INVALIDATED else null
            }
        }

        private fun event(request: ServiceRequest.Call, prepared: Prepared, started: Long,
                          completed: Long, status: ServiceOutcomeStatus, errorCode: String?,
                          resultCount: Int?, material: String): ServiceAuditEvent {
            val tool = context is ServiceCallerContext.ToolAccess
            val authorityHost = authority.current()
            return ServiceAuditEvent(
                requestId = request.requestId,
                capability = request.capability,
                provider = prepared.provider!!.id,
                bindingRevision = prepared.bindingRevision ?: boundRevisions.getValue(request.capability),
                query = prepared.input,
                status = status,
                errorCode = errorCode,
                resultCount = resultCount,
                startedAtMillis = started,
                completedAtMillis = completed,
                principalKind = if (tool) ServicePrincipalKind.TOOL_ACCESS else ServicePrincipalKind.USER_INTENT,
                actor = if (tool) boundHost?.actor else null,
                intentLeaseId = if (tool) null else boundLease?.id,
                attemptId = if (tool) boundHost!!.attemptId else authorityHost.attemptId,
                libraryId = boundLibrary,
                grantRevision = if (tool) boundHost!!.grantRevision else authorityHost.grantRevision,
                configurationRevision = boundConfigurationRevision,
                digestMaterial = material,
                contentDigest = digest(material)
            )
        }

        private fun recordFailure(request: ServiceRequest.Call, prepared: Prepared, started: Long,
                                  completed: Long, reason: ServiceFailureReason, errorCode: String,
                                  text: String? = null) {
            val material = buildString {
                append("kind=").append(request.capability.id).append('\n')
                append("provider=").append(prepared.provider?.id ?: "unknown").append('\n')
                append("request=").append(request.requestId).append('\n')
                append("status=").append(reason.name.lowercase())
                if (text != null) append('\n').append("text=").append(text)
            }
            record(event(request, prepared, started, completed, ServiceOutcomeStatus.FAILED,
                errorCode, null, material))
        }
    }

    private data class Prepared(
        val failure: ServiceFailureReason?,
        val provider: ServiceProviderDefinition? = null,
        val binding: ServiceBindingDraft? = null,
        val bindingRevision: String? = null,
        val input: String? = null,
        val secret: String? = null,
        val credentialReference: String? = null
    )

    private class LibraryState {
        var configRevision: Long = 0
        var legacyVoiceKeyPresent: Boolean = false
        val bindingEpoch = ServiceCapability.entries.associateWith { 1L }.toMutableMap()
        val bindings = mutableMapOf<ServiceCapability, StoredBinding>()
        val credentials = mutableMapOf<String, StoredCredential>()
        val modelRoleRevisions = linkedMapOf(
            "assistant" to "role-assistant-1",
            "orchestrator" to "role-orchestrator-1",
            "worker" to "role-worker-1"
        )
    }

    private data class StoredBinding(val value: ServiceBindingDraft, val revision: Long)
    private data class StoredCredential(
        val value: String,
        val capability: ServiceCapability,
        val provider: String,
        val endpoint: String,
        val revision: Long
    )
}

object ProductionServiceBindingsFactory : ServiceBindingsFactory {
    override fun open(root: File, environment: ServiceEnvironment): ServiceBindings =
        ProductionServiceBindings(root, environment)
}

private fun ServiceAuditEvent.toJson(): JSONObject = JSONObject()
    .put("requestId", requestId)
    .put("capability", capability.id)
    .put("provider", provider)
    .put("bindingRevision", bindingRevision)
    .put("query", query ?: JSONObject.NULL)
    .put("status", status.name)
    .put("errorCode", errorCode ?: JSONObject.NULL)
    .put("resultCount", resultCount ?: JSONObject.NULL)
    .put("startedAtMillis", startedAtMillis)
    .put("completedAtMillis", completedAtMillis)
    .put("principalKind", principalKind.name)
    .put("actor", actor ?: JSONObject.NULL)
    .put("intentLeaseId", intentLeaseId ?: JSONObject.NULL)
    .put("attemptId", attemptId)
    .put("libraryId", libraryId)
    .put("grantRevision", grantRevision)
    .put("configurationRevision", configurationRevision)
    .put("digestMaterial", digestMaterial)
    .put("contentDigest", contentDigest)
