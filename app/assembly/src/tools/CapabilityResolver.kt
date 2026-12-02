package com.mindtravel.reduction.app.assembly.tools

import com.mindtravel.reduction.runtime.api.capability.CapabilityActor
import com.mindtravel.reduction.runtime.api.capability.CapabilityCallContext
import com.mindtravel.reduction.runtime.api.capability.CapabilityCatalogEntry
import com.mindtravel.reduction.runtime.api.capability.CapabilityContext
import com.mindtravel.reduction.runtime.api.capability.CapabilityId
import com.mindtravel.reduction.runtime.api.capability.CapabilityPhase
import com.mindtravel.reduction.runtime.api.capability.CapabilityReason
import com.mindtravel.reduction.runtime.api.capability.CapabilityToolDeclaration
import com.mindtravel.reduction.runtime.api.capability.EffectiveCapabilities
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.permissions.CapabilityAccess
import com.mindtravel.reduction.plugin.standard.settings.SearchSettings
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.api.search.SearchBinding
import com.mindtravel.reduction.runtime.api.search.SearchBindingVersion
import com.mindtravel.reduction.runtime.api.search.SearchFailureCode
import com.mindtravel.reduction.runtime.api.search.SearchOutcome
import com.mindtravel.reduction.runtime.api.search.SearchProviderBinding
import com.mindtravel.reduction.runtime.api.search.SearchProviderDescriptor
import com.mindtravel.reduction.runtime.api.search.SearchProviderOutcome
import com.mindtravel.reduction.runtime.api.search.SearchProviderRegistry
import com.mindtravel.reduction.runtime.api.search.SearchRequest
import com.mindtravel.reduction.runtime.api.search.SearchSendProgress
import com.mindtravel.reduction.runtime.api.search.SearchService
import java.net.URI
import java.util.UUID
import java.util.concurrent.CancellationException

/** The real actor, phase and generations of one turn. The resolver never infers them from a tool name. */
data class CapabilityRequest(
    val actor: CapabilityActor,
    val phase: CapabilityPhase,
    val workspaceId: String,
    val hostId: String,
    val executionGeneration: String,
    val deviceGeneration: String,
    val authorizationGeneration: String,
    val callId: String = UUID.randomUUID().toString(),
    val cancellation: CancelSignal? = null
)

data class BoundSearch(
    val service: SearchService,
    val binding: SearchBinding,
    val providerId: String,
    val bindingVersion: String,
    val endpointRef: String
)

data class CapabilityResolution(
    val effective: EffectiveCapabilities,
    val search: BoundSearch? = null
) {
    val callableDeclarations: List<CapabilityToolDeclaration> = effective.callable.mapNotNull { it.declaration }
}

/**
 * Merges configuration, installed providers and permission facts into one result used for both
 * declarations and execution. An unavailable capability still has a structured reason.
 */
class CapabilityResolver(
    private val searchSettings: SearchSettings,
    private val providers: SearchProviderRegistry,
    private val access: CapabilityAccess = CapabilityAccess(),
    private val workspaceDeniedTools: (String) -> Set<String> = { project ->
        WorkflowPolicy.workspace(project).denyTools
    }
) {
    fun resolve(request: CapabilityRequest): CapabilityResolution {
        val context = CapabilityContext(CapabilityId.WEB_SEARCH, request.actor, request.phase,
            request.workspaceId, request.executionGeneration, request.deviceGeneration,
            request.authorizationGeneration, request.hostId)
        val denied = try {
            workspaceDeniedTools(request.workspaceId)
        } catch (_: Throwable) {
            return unavailable(context, CapabilityReason.DENIED_BY_WORKSPACE)
        }
        val decision = access.evaluate(context, denied)
        if (!decision.allowed) return unavailable(context, decision.reason)

        val binding = searchSettings.bindingFor(request.actor)
            ?: return unavailable(context, CapabilityReason.MISSING_BINDING)
        if (!binding.isFor(request.hostId) || binding.endpointRef.hostId != request.hostId)
            return unavailable(context, CapabilityReason.MISSING_BINDING)
        val factory = providers.factory(binding.providerId)
            ?: return unavailable(context,
                if (providers.known(binding.providerId)) CapabilityReason.PROVIDER_NOT_INSTALLED
                else CapabilityReason.PROVIDER_UNSUPPORTED)
        val provider = factory.descriptor

        val workspaceGeneration = CapabilityAccess.workspaceGeneration(request.workspaceId, denied)
        val lease = searchSettings.inspectLease(
            bindingId = binding.id,
            providerId = provider.id,
            providerInstance = provider.instance,
            credentialRequired = provider.credentialRequired,
            purpose = provider.purpose,
            authorizationGeneration = request.authorizationGeneration,
            workspaceGeneration = workspaceGeneration
        )
        if (lease.inspection.reason != CapabilityReason.READY) {
            return unavailable(context, lease.inspection.reason, provider.id)
        }
        val actualBinding = requireNotNull(lease.inspection.binding)
        val version = requireNotNull(lease.inspection.version)
        val service = BoundSearchService(
            settings = searchSettings,
            providers = providers,
            access = access,
            request = request,
            context = context,
            provider = provider,
            bindingId = actualBinding.id,
            endpointRef = actualBinding.endpointRef.id,
            expectedVersion = version,
            workspaceDeniedTools = workspaceDeniedTools
        )
        val entry = CapabilityCatalogEntry(CapabilityId.WEB_SEARCH,
            DECLARATION.copy(credentialRequired = provider.credentialRequired), CapabilityReason.READY,
            version.token, provider.id)
        val effective = EffectiveCapabilities(context = context, catalog = listOf(entry),
            bindingVersion = version.token)
        return CapabilityResolution(effective, BoundSearch(service, actualBinding, provider.id,
            version.token, actualBinding.endpointRef.id))
    }

    private fun unavailable(context: CapabilityContext, reason: CapabilityReason,
                            providerId: String? = null): CapabilityResolution {
        val entry = CapabilityCatalogEntry(CapabilityId.WEB_SEARCH, DECLARATION, reason, null, providerId)
        return CapabilityResolution(EffectiveCapabilities(context = context, catalog = listOf(entry)))
    }

    companion object {
        val DECLARATION = CapabilityToolDeclaration(
            name = "web_search",
            capability = CapabilityId.WEB_SEARCH,
            protocolVersion = 1,
            factoryId = "search.bound",
            dependencies = emptySet(),
            credentialRequired = true
        )
    }
}

/**
 * A handle is bound to the exact configuration, credential record, endpoint record, provider
 * instance and authorisation/workspace generation it was declared with.
 *
 * It rechecks the local send boundary immediately before the adapter sees a credential. After a
 * request is sent, cancellation only stops local work; the outcome records actual progress and
 * never claims that the remote service withdrew the request.
 */
private class BoundSearchService(
    private val settings: SearchSettings,
    private val providers: SearchProviderRegistry,
    private val access: CapabilityAccess,
    private val request: CapabilityRequest,
    private val context: CapabilityContext,
    private val provider: SearchProviderDescriptor,
    private val bindingId: String,
    private val endpointRef: String,
    private val expectedVersion: SearchBindingVersion,
    private val workspaceDeniedTools: (String) -> Set<String>
) : SearchService {
    @Volatile private var progress = SearchSendProgress()
    @Volatile private var activeSecret: String? = null

    override fun search(searchRequest: SearchRequest, call: CapabilityCallContext): SearchOutcome {
        if (!sameContext(call)) return preSendFailure(CapabilityReason.PERMISSION_DENIED,
            SearchFailureCode.PERMISSION_DENIED)
        val cancellation = call.cancellation ?: request.cancellation
        try {
            cancellation?.ensureActive()
            val denied = try {
                workspaceDeniedTools(request.workspaceId)
            } catch (_: Throwable) {
                return preSendFailure(CapabilityReason.PERMISSION_DENIED, SearchFailureCode.PERMISSION_DENIED)
            }
            val currentPermission = access.recheck(context, denied)
            if (!currentPermission.allowed) {
                return preSendFailure(CapabilityReason.PERMISSION_DENIED, SearchFailureCode.PERMISSION_DENIED)
            }
            val workspaceGeneration = CapabilityAccess.workspaceGeneration(request.workspaceId, denied)
            val lease = settings.currentLease(
                bindingId = bindingId,
                providerId = provider.id,
                providerInstance = provider.instance,
                credentialRequired = provider.credentialRequired,
                purpose = provider.purpose,
                authorizationGeneration = context.authorizationGeneration,
                workspaceGeneration = workspaceGeneration
            )
            if (lease.inspection.reason != CapabilityReason.READY) {
                return preSendFailure(CapabilityReason.BINDING_CHANGED, SearchFailureCode.BINDING_CHANGED)
            }
            val currentVersion = requireNotNull(lease.inspection.version)
            if (currentVersion.token != expectedVersion.token) {
                return preSendFailure(CapabilityReason.BINDING_CHANGED, SearchFailureCode.BINDING_CHANGED)
            }
            val endpoint = requireNotNull(lease.inspection.endpoint)
            if (!schemeAllowed(endpoint.baseUrl)) {
                return preSendFailure(CapabilityReason.ENDPOINT_UNBOUND, SearchFailureCode.NOT_SENT)
            }
            val credential = lease.inspection.credential
            if (provider.credentialRequired && credential == null) {
                return preSendFailure(CapabilityReason.BINDING_CHANGED, SearchFailureCode.BINDING_CHANGED)
            }
            val secret = try {
                credential?.let { settings.revealSecret(it) }
            } catch (_: Throwable) {
                return preSendFailure(CapabilityReason.BINDING_CHANGED, SearchFailureCode.BINDING_CHANGED)
            }
            activeSecret = secret
            val factory = providers.factory(provider.id)
                ?: return preSendFailure(CapabilityReason.PROVIDER_UNSUPPORTED,
                    SearchFailureCode.PROVIDER_UNSUPPORTED)
            val providerBinding = SearchProviderBinding(
                descriptor = provider,
                endpoint = endpoint.baseUrl,
                credential = secret?.let { value -> { value } },
                bindingVersion = currentVersion.token,
                callId = call.callId,
                cancellation = cancellation,
                progress = { update -> progress = update }
            )
            val bound = factory.bind(providerBinding)
            cancellation?.ensureActive()
            return when (val outcome = bound.search(searchRequest, providerBinding)) {
                is SearchProviderOutcome.Received -> {
                    progress = outcome.progress
                    if (outcome.results.isEmpty())
                        SearchOutcome.Empty(call.callId, provider.id, currentVersion.token, endpointRef)
                    else SearchOutcome.Results(call.callId, provider.id, currentVersion.token,
                        outcome.results, endpointRef)
                }
                is SearchProviderOutcome.Failed -> {
                    progress = outcome.progress
                    SearchOutcome.Failure(call.callId, provider.id, currentVersion.token, outcome.code,
                        redact(outcome.message, secret), outcome.httpStatus,
                        outcome.progress.requestSent, outcome.progress)
                }
            }
        } catch (error: CancellationException) {
            return SearchOutcome.Failure(call.callId, provider.id, expectedVersion.token,
                SearchFailureCode.CANCELLED, "搜索已取消", requestSent = progress.requestSent,
                progress = progress)
        } catch (error: HttpStatusException) {
            return exceptionFailure(call.callId, error.status, error.message ?: "搜索失败")
        } catch (error: NetworkException) {
            return exceptionFailure(call.callId, null, error.message ?: "网络连接中断",
                SearchFailureCode.NETWORK_FAILED)
        } catch (error: ApiException) {
            return exceptionFailure(call.callId, null, error.message ?: "搜索失败",
                SearchFailureCode.UNKNOWN)
        } catch (error: Throwable) {
            return exceptionFailure(call.callId, null, error.message ?: "搜索失败",
                SearchFailureCode.UNKNOWN)
        }
    }

    private fun sameContext(call: CapabilityCallContext): Boolean =
        call.capability == context.capability &&
            call.actor == context.actor &&
            call.phase == context.phase &&
            call.workspaceId == context.workspaceId &&
            call.executionGeneration == context.executionGeneration &&
            call.deviceGeneration == context.deviceGeneration &&
            call.authorizationGeneration == context.authorizationGeneration &&
            call.hostId == context.hostId &&
            call.callId == request.callId

    private fun preSendFailure(reason: CapabilityReason, code: SearchFailureCode): SearchOutcome.Failure =
        SearchOutcome.Failure(request.callId, provider.id, expectedVersion.token, code,
            reason.wire, requestSent = false, progress = SearchSendProgress(), reason = reason)

    private fun exceptionFailure(callId: String, status: Int?, message: String,
                                 defaultCode: SearchFailureCode? = null): SearchOutcome.Failure {
        val code = defaultCode ?: when (status) {
            401, 403 -> SearchFailureCode.AUTH_FAILED
            429 -> SearchFailureCode.RATE_LIMITED
            else -> SearchFailureCode.HTTP_ERROR
        }
        return SearchOutcome.Failure(callId, provider.id, expectedVersion.token, code,
            redact(message, activeSecret), status, progress.requestSent, progress)
    }

    private fun redact(message: String, secret: String?): String {
        if (secret.isNullOrBlank()) return message.take(500)
        return message.replace(secret, "[redacted]").take(500)
    }

    private fun schemeAllowed(baseUrl: String): Boolean = runCatching {
        val scheme = URI(baseUrl).scheme?.lowercase() ?: return false
        scheme in provider.endpointSchemes
    }.getOrDefault(false)
}
