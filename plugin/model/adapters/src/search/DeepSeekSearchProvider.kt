package com.mindtravel.reduction.plugin.model.adapters.search

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp
import com.mindtravel.reduction.runtime.api.search.SearchFailureCode
import com.mindtravel.reduction.runtime.api.search.SearchProvider
import com.mindtravel.reduction.runtime.api.search.SearchProviderBinding
import com.mindtravel.reduction.runtime.api.search.SearchProviderDescriptor
import com.mindtravel.reduction.runtime.api.search.SearchProviderFactory
import com.mindtravel.reduction.runtime.api.search.SearchProviderOutcome
import com.mindtravel.reduction.runtime.api.search.SearchRequest
import com.mindtravel.reduction.runtime.api.search.SearchSendProgress
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CancellationException

/**
 * The DeepSeek Search adapter. It owns the wire protocol, the endpoint path and the auth header,
 * and receives the provider, endpoint and credential reference only through an already authorised
 * [SearchProviderBinding]. It never reads AppSettings, a role model key or a voice key.
 */
class DeepSeekSearchProviderFactory(
    private val client: OkHttpClient? = null,
    override val descriptor: SearchProviderDescriptor = DESCRIPTOR,
    private val log: (String) -> Unit = {}
) : SearchProviderFactory {

    init {
        require(descriptor.id == PROVIDER_ID) { "DeepSeek 搜索工厂不能声明其他提供方：${descriptor.id}" }
    }

    override fun bind(binding: SearchProviderBinding): SearchProvider {
        require(binding.descriptor.id == descriptor.id) {
            "搜索绑定提供方 ${binding.descriptor.id} 与工厂 ${descriptor.id} 不符"
        }
        return DeepSeekSearchProvider(client, descriptor, log)
    }

    companion object {
        const val PROVIDER_ID = "deepseek"
        const val PURPOSE = "search"
        const val INSTANCE = "deepseek-tools-search-v1"
        const val SEARCH_PATH = "/v1/tools/search"

        val DESCRIPTOR = SearchProviderDescriptor(
            id = PROVIDER_ID,
            protocolVersion = 1,
            instance = INSTANCE,
            credentialRequired = true,
            purpose = PURPOSE,
            endpointSchemes = setOf("https", "http")
        )
    }
}

private class DeepSeekSearchProvider(
    private val client: OkHttpClient?,
    private val descriptor: SearchProviderDescriptor,
    private val log: (String) -> Unit
) : SearchProvider {

    override fun search(request: SearchRequest, binding: SearchProviderBinding): SearchProviderOutcome {
        var progress = SearchSendProgress()
        var secret: String? = null

        fun report(next: SearchSendProgress) {
            progress = next
            binding.progress(next)
        }

        fun failure(code: SearchFailureCode, message: String, status: Int? = null) =
            SearchProviderOutcome.Failed(code, safe(message, secret), status, progress)

        return try {
            binding.cancellation?.ensureActive()
            if (!endpointAllowed(binding.endpoint)) {
                return failure(SearchFailureCode.NOT_SENT, "搜索端点协议或地址不受支持")
            }
            secret = binding.credential?.invoke()
            if (descriptor.credentialRequired && secret.isNullOrBlank()) {
                return failure(SearchFailureCode.NOT_SENT, "搜索凭据为空")
            }

            val body = JSONObject()
                .put("query", request.query)
                .put("count", request.count)
                .put("need_content", false)
            val http = DeepSeekHttp(
                client = client,
                baseUrl = binding.endpoint.trimEnd('/'),
                optionalKey = !descriptor.credentialRequired,
                log = log
            )
            val response = http.postJsonObserved(
                path = DeepSeekSearchProviderFactory.SEARCH_PATH,
                apiKey = secret.orEmpty(),
                body = body,
                cancellation = binding.cancellation,
                onProgress = { next -> report(next) }
            )
            SearchProviderOutcome.Received(decodeDeepSeekSearchResults(response), progress)
        } catch (cancelled: CancellationException) {
            failure(SearchFailureCode.CANCELLED, "搜索已取消")
        } catch (http: HttpStatusException) {
            failure(when (http.status) {
                401, 403 -> SearchFailureCode.AUTH_FAILED
                429 -> SearchFailureCode.RATE_LIMITED
                else -> SearchFailureCode.HTTP_ERROR
            }, http.message ?: "搜索服务返回 HTTP ${http.status}", http.status)
        } catch (network: NetworkException) {
            val code = if (network.cause is SocketTimeoutException || network.message?.contains("超时") == true)
                SearchFailureCode.TIMEOUT else SearchFailureCode.NETWORK_FAILED
            failure(code, network.message ?: "搜索网络连接中断")
        } catch (invalid: ApiException) {
            failure(SearchFailureCode.INVALID_RESPONSE, invalid.message ?: "搜索响应格式错误")
        } catch (error: Throwable) {
            failure(SearchFailureCode.UNKNOWN, error.message ?: "搜索失败")
        }
    }

    private fun endpointAllowed(endpoint: String): Boolean = runCatching {
        val uri = URI(endpoint)
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in descriptor.endpointSchemes) return false
        if (scheme == "http") return isLoopback(uri.host)
        true
    }.getOrDefault(false)

    private fun isLoopback(host: String?): Boolean {
        val normalized = host?.trim('[', ']')?.lowercase() ?: return false
        return normalized in LoopbackHosts.plain
    }

    private fun safe(message: String, secret: String?): String {
        val redacted = if (secret.isNullOrBlank()) message else message.replace(secret, "[redacted]")
        return redacted.take(500)
    }
}
