package com.mindtravel.reduction.runtime.api.search

import com.mindtravel.reduction.runtime.api.capability.CapabilityCallContext
import com.mindtravel.reduction.runtime.api.CancelSignal
import java.security.MessageDigest

/** A search result is data, not a capability. The old chat value types migrate to this package. */
data class SearchResult(
    val title: String,
    val url: String,
    val summary: String,
    /** The page's own text when the provider returned it; empty otherwise. */
    val content: String = ""
)

/** Business parameters only. Provider, endpoint, credential and role never travel in model arguments. */
data class SearchRequest(
    val query: String,
    val count: Int = 5
) {
    init {
        require(query.isNotBlank()) { "query 为空" }
        require(query.codePointCount(0, query.length) in 1..128) { "query 需要 1 到 128 个 Unicode 字符" }
        require(count in 1..50) { "count 需要 1 到 50" }
    }
}

/** A reference is meaningful only on the host that owns the protected record. */
data class SearchCredentialRef(val hostId: String, val id: String) {
    init {
        require(hostId.isNotBlank()) { "凭据引用缺少宿主身份" }
        require(id.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "凭据引用 ID 无效" }
    }
}

data class SearchEndpointRef(val hostId: String, val id: String) {
    init {
        require(hostId.isNotBlank()) { "端点引用缺少宿主身份" }
        require(id.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "端点引用 ID 无效" }
    }
}

/**
 * Versioned, secret-free search configuration. [revision] is the binding revision; rotating a
 * credential or endpoint record in place must not be hidden by keeping this number unchanged.
 */
data class SearchBinding(
    val id: String,
    val enabled: Boolean,
    val providerId: String,
    val endpointRef: SearchEndpointRef,
    val credentialRef: SearchCredentialRef?,
    val revision: Long
) {
    init {
        require(id.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "搜索绑定 ID 无效" }
        require(providerId.isNotBlank()) { "搜索提供方为空" }
        require(revision >= 1) { "搜索绑定修订号无效" }
        require(credentialRef == null || credentialRef.hostId == endpointRef.hostId) {
            "搜索绑定引用了不同宿主的记录"
        }
    }

    fun isFor(hostId: String) = endpointRef.hostId == hostId && (credentialRef == null || credentialRef.hostId == hostId)
}

/**
 * The complete local version that a saved tool handle must present before it may send a request.
 * It covers configuration, credential record, endpoint record, provider instance and the
 * authorisation/workspace generation. Unrelated voice or chat settings are deliberately absent.
 */
data class SearchBindingVersion(
    val configurationRevision: Long,
    val bindingRevision: Long,
    val credentialRevision: Long?,
    val endpointRevision: Long,
    val providerInstance: String,
    val authorizationGeneration: String,
    val workspaceGeneration: String,
    val hostId: String
) {
    init {
        require(configurationRevision >= 0) { "配置修订号无效" }
        require(bindingRevision >= 1) { "绑定修订号无效" }
        require(endpointRevision >= 1) { "端点修订号无效" }
        require(providerInstance.isNotBlank()) { "提供方实例为空" }
        require(authorizationGeneration.isNotBlank()) { "授权代次为空" }
        require(workspaceGeneration.isNotBlank()) { "工作区代次为空" }
        require(hostId.isNotBlank()) { "宿主身份为空" }
    }

    fun components(): Map<String, String> = linkedMapOf(
        "configurationRevision" to configurationRevision.toString(),
        "bindingRevision" to bindingRevision.toString(),
        "credentialRevision" to (credentialRevision?.toString() ?: "none"),
        "endpointRevision" to endpointRevision.toString(),
        "providerInstance" to providerInstance,
        "authorizationGeneration" to authorizationGeneration,
        "workspaceGeneration" to workspaceGeneration,
        "hostId" to hostId
    )

    /** Stable token, safe to place in logs and snapshots. */
    val token: String by lazy {
        val canonical = components().entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${it.value}" }
        MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

/** Provider facts needed to bind and version an adapter instance. */
data class SearchProviderDescriptor(
    val id: String,
    val protocolVersion: Int,
    val instance: String,
    val credentialRequired: Boolean = true,
    val purpose: String = "search",
    val endpointSchemes: Set<String> = setOf("https")
) {
    init {
        require(id.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "搜索提供方 ID 无效" }
        require(protocolVersion >= 1) { "搜索协议版本无效" }
        require(instance.isNotBlank()) { "提供方实例为空" }
        require(purpose.isNotBlank()) { "凭据用途为空" }
        require(endpointSchemes.isNotEmpty()) { "提供方未声明端点协议" }
    }
}

/** What an adapter may see. [endpoint] and the credential accessor never enter a snapshot. */
data class SearchProviderBinding(
    val descriptor: SearchProviderDescriptor,
    val endpoint: String,
    val credential: (() -> String?)?,
    val bindingVersion: String,
    val callId: String,
    val cancellation: CancelSignal?,
    val progress: (SearchSendProgress) -> Unit
) {
    init {
        require(endpoint.isNotBlank()) { "搜索端点为空" }
        require(bindingVersion.isNotBlank()) { "绑定版本为空" }
        require(!descriptor.credentialRequired || credential != null) { "提供方需要凭据却未绑定" }
    }
}

/** Records what actually happened at the send boundary. A sent request is never reported as withdrawn. */
data class SearchSendProgress(
    val requestSent: Boolean = false,
    val bytesSent: Long? = null,
    val responseStarted: Boolean = false,
    val remoteWithdrawal: Boolean = false
) {
    init {
        require(!remoteWithdrawal) { "已发送的 HTTP 请求不能声称被远端撤回" }
        require(bytesSent == null || bytesSent >= 0) { "发送字节数无效" }
    }

    fun sent(bytes: Long? = bytesSent): SearchSendProgress =
        copy(requestSent = true, bytesSent = bytes)

    fun responding(): SearchSendProgress = copy(responseStarted = true)
}

enum class SearchFailureCode(val wire: String) {
    AUTH_FAILED("auth_failed"),
    RATE_LIMITED("rate_limited"),
    NETWORK_FAILED("network_failed"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled"),
    INVALID_RESPONSE("invalid_response"),
    HTTP_ERROR("http_error"),
    NOT_SENT("not_sent"),
    PROVIDER_UNSUPPORTED("provider_unsupported"),
    BINDING_CHANGED("binding_changed"),
    PERMISSION_DENIED("permission_denied"),
    INVALID_REQUEST("invalid_request"),
    UNKNOWN("unknown")
}

/** Adapter-level outcome. An empty list is a successful, explicit empty result. */
sealed interface SearchProviderOutcome {
    data class Received(
        val results: List<SearchResult>,
        val progress: SearchSendProgress
    ) : SearchProviderOutcome

    data class Failed(
        val code: SearchFailureCode,
        val message: String,
        val httpStatus: Int? = null,
        val progress: SearchSendProgress
    ) : SearchProviderOutcome
}

interface SearchProvider {
    fun search(request: SearchRequest, binding: SearchProviderBinding): SearchProviderOutcome
}

/** Implemented by plugin/model/adapters; the factory owns provider protocol and authentication. */
interface SearchProviderFactory {
    val descriptor: SearchProviderDescriptor
    fun bind(binding: SearchProviderBinding): SearchProvider
}

/** Installed and known-but-unavailable providers are different observable reasons. */
class SearchProviderRegistry(
    factories: List<SearchProviderFactory> = emptyList(),
    private val knownButUnavailable: Set<String> = emptySet()
) {
    private val byId = factories.associateBy { it.descriptor.id }

    init {
        require(byId.size == factories.size) { "重复的搜索提供方" }
        require(knownButUnavailable.none { it in byId }) { "已安装的提供方不能再标记为不可用" }
    }

    fun factory(id: String): SearchProviderFactory? = byId[id]
    fun installed(id: String): Boolean = id in byId
    fun known(id: String): Boolean = id in byId || id in knownButUnavailable
    fun descriptors(): List<SearchProviderDescriptor> = byId.values.map { it.descriptor }.sortedBy { it.id }
}

/** The only search execution port. It never accepts a raw key from a caller. */
fun interface SearchService {
    fun search(request: SearchRequest, context: CapabilityCallContext): SearchOutcome
}

sealed interface SearchOutcome {
    val callId: String
    val providerId: String
    val bindingVersion: String

    data class Results(
        override val callId: String,
        override val providerId: String,
        override val bindingVersion: String,
        val results: List<SearchResult>,
        val endpointRef: String
    ) : SearchOutcome

    data class Empty(
        override val callId: String,
        override val providerId: String,
        override val bindingVersion: String,
        val endpointRef: String
    ) : SearchOutcome

    data class Failure(
        override val callId: String,
        override val providerId: String,
        override val bindingVersion: String,
        val code: SearchFailureCode,
        val message: String,
        val httpStatus: Int? = null,
        val requestSent: Boolean = false,
        val progress: SearchSendProgress = SearchSendProgress(),
        val reason: com.mindtravel.reduction.runtime.api.capability.CapabilityReason? = null
    ) : SearchOutcome
}
