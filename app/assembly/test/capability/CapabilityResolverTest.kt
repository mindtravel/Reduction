package com.mindtravel.reduction.app.assembly.capability

import com.mindtravel.reduction.app.assembly.tools.CapabilityRequest
import com.mindtravel.reduction.app.assembly.tools.CapabilityResolution
import com.mindtravel.reduction.app.assembly.tools.CapabilityResolver
import com.mindtravel.reduction.runtime.api.capability.CapabilityActor
import com.mindtravel.reduction.runtime.api.capability.CapabilityCallContext
import com.mindtravel.reduction.runtime.api.capability.CapabilityId
import com.mindtravel.reduction.runtime.api.capability.CapabilityPhase
import com.mindtravel.reduction.runtime.api.capability.CapabilityReason
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.permissions.CapabilityAccess
import com.mindtravel.reduction.plugin.standard.settings.ProtectedSearchStorage
import com.mindtravel.reduction.plugin.standard.settings.ProtectedSearchTransaction
import com.mindtravel.reduction.plugin.standard.settings.SearchCredentialRecord
import com.mindtravel.reduction.plugin.standard.settings.SearchEndpointRecord
import com.mindtravel.reduction.plugin.standard.settings.SearchSettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.runtime.api.search.SearchBinding
import com.mindtravel.reduction.runtime.api.search.SearchBindingVersion
import com.mindtravel.reduction.runtime.api.search.SearchCredentialRef
import com.mindtravel.reduction.runtime.api.search.SearchEndpointRef
import com.mindtravel.reduction.runtime.api.search.SearchFailureCode
import com.mindtravel.reduction.runtime.api.search.SearchOutcome
import com.mindtravel.reduction.runtime.api.search.SearchProvider
import com.mindtravel.reduction.runtime.api.search.SearchProviderBinding
import com.mindtravel.reduction.runtime.api.search.SearchProviderDescriptor
import com.mindtravel.reduction.runtime.api.search.SearchProviderFactory
import com.mindtravel.reduction.runtime.api.search.SearchProviderOutcome
import com.mindtravel.reduction.runtime.api.search.SearchProviderRegistry
import com.mindtravel.reduction.runtime.api.search.SearchRequest
import com.mindtravel.reduction.runtime.api.search.SearchResult
import com.mindtravel.reduction.runtime.api.search.SearchSendProgress
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec

class CapabilityResolverTest {
    private val host = "fixture-host"
    private val workspace = "workspace-a"
    private val providerId = "fixture-search"
    private val endpointRef = SearchEndpointRef(host, "endpoint-main")
    private val credentialRef = SearchCredentialRef(host, "credential-main")
    private val searchSentinel = "SEARCH_SENTINEL_BOUND"
    private val voiceSentinel = "VOICE_SENTINEL_UNBOUND"

    private class MapStorage : ProtectedSearchStorage {
        val values = linkedMapOf<String, String?>()
        override fun <T> transaction(work: ProtectedSearchTransaction.() -> T): T = work(object : ProtectedSearchTransaction {
            override fun read(key: String): String? = values[key]
            override fun write(key: String, value: String?) {
                if (value == null) values.remove(key) else values[key] = value
            }
        })
    }

    private fun cipher() = SettingsCipher(SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES"))

    private fun settings(storage: MapStorage = MapStorage()): SearchSettings =
        SearchSettings(storage, cipher(), host)

    private fun seed(settings: SearchSettings, baseUrl: String, enabled: Boolean = true,
                     secret: String = searchSentinel, provider: String = providerId,
                     withCredential: Boolean = true) {
        settings.putEndpoint(SearchEndpointRecord(endpointRef, provider, baseUrl, 1))
        if (withCredential) settings.putCredential(SearchCredentialRecord(credentialRef, provider, "search",
            endpointRef, 1, 1, secret))
        settings.putBinding(SearchBinding("default", enabled, provider, endpointRef,
            if (withCredential) credentialRef else null, 1))
    }

    private fun request(actor: CapabilityActor = CapabilityActor.WORKER,
                        phase: CapabilityPhase = CapabilityPhase.EXECUTE,
                        callId: String = "call-fixture",
                        cancellation: CancelSignal? = null) =
        CapabilityRequest(actor, phase, workspace, host, "exec-gen", "device-gen", "auth-gen", callId, cancellation)

    private fun call(resolution: CapabilityResolution, actor: CapabilityActor = CapabilityActor.WORKER,
                     phase: CapabilityPhase = CapabilityPhase.EXECUTE, callId: String = "call-fixture",
                     cancellation: CancelSignal? = null) = CapabilityCallContext(
        CapabilityId.WEB_SEARCH, actor, phase, workspace, "exec-gen", "device-gen", "auth-gen", host, callId,
        resolution.effective.bindingVersion, cancellation)

    private fun resolver(settings: SearchSettings, factories: List<SearchProviderFactory>,
                         access: CapabilityAccess = CapabilityAccess(compiled = { _, _ -> true }),
                         denied: (String) -> Set<String> = { emptySet() }) =
        CapabilityResolver(settings, SearchProviderRegistry(factories), access, denied)

    private data class Captured(val method: String, val path: String, val authorization: String?, val body: String)

    private class FixtureHttp : AutoCloseable {
        val requests = CopyOnWriteArrayList<Captured>()
        var response: () -> Pair<Int, String> = { 200 to """{"results":[]}""" }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
        init {
            server.createContext("/") { exchange ->
                val body = exchange.requestBody.use { String(it.readBytes(), Charsets.UTF_8) }
                requests += Captured(exchange.requestMethod, exchange.requestURI.toString(),
                    exchange.requestHeaders.getFirst("Authorization"), body)
                val (status, text) = response()
                val bytes = text.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }
        override fun close() = server.stop(0)
    }

    private class FixtureProviderFactory(
        override val descriptor: SearchProviderDescriptor,
        private val http: FixtureHttp,
        var respond: ((SearchProviderBinding, SearchRequest) -> SearchProviderOutcome)? = null
    ) : SearchProviderFactory {
        override fun bind(binding: SearchProviderBinding): SearchProvider = object : SearchProvider {
            override fun search(request: SearchRequest, providerBinding: SearchProviderBinding): SearchProviderOutcome {
                respond?.let { handler -> return handler(providerBinding, request) }
                val body = JSONObject().put("query", request.query).put("count", request.count).toString()
                val bytes = body.toByteArray(Charsets.UTF_8)
                providerBinding.progress(SearchSendProgress().sent(bytes.size.toLong()))
                val connection = URL(providerBinding.endpoint.trimEnd('/') + "/v1/tools/search")
                    .openConnection(Proxy.NO_PROXY) as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                providerBinding.credential?.invoke()?.takeIf(String::isNotBlank)?.let {
                    connection.setRequestProperty("Authorization", "Bearer $it")
                }
                connection.doOutput = true
                connection.outputStream.use { it.write(bytes) }
                val status = connection.responseCode
                val text = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                providerBinding.progress(SearchSendProgress().sent(bytes.size.toLong()).responding())
                return when {
                    status == 401 || status == 403 -> SearchProviderOutcome.Failed(SearchFailureCode.AUTH_FAILED,
                        "fixture denied", status, SearchSendProgress().sent(bytes.size.toLong()))
                    status == 429 -> SearchProviderOutcome.Failed(SearchFailureCode.RATE_LIMITED,
                        "fixture limited", status, SearchSendProgress().sent(bytes.size.toLong()))
                    status !in 200..299 -> SearchProviderOutcome.Failed(SearchFailureCode.HTTP_ERROR,
                        "fixture http $status", status, SearchSendProgress().sent(bytes.size.toLong()))
                    else -> parse(text, bytes.size.toLong())
                }
            }
        }

        private fun parse(text: String, sentBytes: Long): SearchProviderOutcome {
            val progress = SearchSendProgress().sent(sentBytes).responding()
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return SearchProviderOutcome.Failed(SearchFailureCode.INVALID_RESPONSE,
                    "malformed JSON", progress = progress)
            val results = json.optJSONArray("results")
                ?: return SearchProviderOutcome.Failed(SearchFailureCode.INVALID_RESPONSE,
                    "missing results", progress = progress)
            val parsed = (0 until results.length()).mapNotNull { index ->
                val item = results.optJSONObject(index) ?: return@mapNotNull null
                val url = item.optString("url").takeIf(String::isNotBlank) ?: return@mapNotNull null
                SearchResult(item.optString("title").ifBlank { url }, url, item.optString("summary"))
            }
            return SearchProviderOutcome.Received(parsed, progress)
        }
    }

    private fun factory(http: FixtureHttp) = FixtureProviderFactory(
        SearchProviderDescriptor(providerId, 1, "fixture-v1", credentialRequired = true,
            endpointSchemes = setOf("http", "https")), http)

    @Test fun legalBindingSendsOnlyTheExplicitSearchCredentialToLocalHttp() {
        FixtureHttp().use { http ->
            http.response = { 200 to """{"results":[{"title":"Fixture","url":"https://example.invalid/a","summary":"S"}]}""" }
            val settings = settings()
            seed(settings, http.baseUrl)
            val resolution = resolver(settings, listOf(factory(http))).resolve(request())

            assertEquals(CapabilityReason.READY, resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNotNull(resolution.search)
            assertFalse(resolution.effective.toSafeJson().toString().contains(searchSentinel))
            assertFalse(resolution.effective.toSafeJson().toString().contains("127.0.0.1"))

            val outcome = resolution.search!!.service.search(SearchRequest("fixture query", 3), call(resolution))
            assertTrue(outcome is SearchOutcome.Results)
            assertEquals("Fixture", (outcome as SearchOutcome.Results).results.single().title)
            assertEquals(1, http.requests.size)
            val sent = http.requests.single()
            assertEquals("POST", sent.method)
            assertEquals("/v1/tools/search", sent.path)
            assertEquals("Bearer $searchSentinel", sent.authorization)
            assertFalse("The voice sentinel must never be sent", sent.authorization.orEmpty().contains(voiceSentinel))
            assertTrue(JSONObject(sent.body).similar(JSONObject().put("query", "fixture query").put("count", 3)))
        }
    }

    @Test fun sealedRecordMetadataMismatchIsRejectedBeforeProviderHttp() {
        FixtureHttp().use { http ->
            val storage = MapStorage()
            val settings = settings(storage)
            seed(settings, http.baseUrl)
            val resolution = resolver(settings, listOf(factory(http))).resolve(request())
            assertEquals(CapabilityReason.READY, resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            val swapped = JSONObject().put("version", 1).put("hostId", host)
                .put("id", credentialRef.id).put("providerId", "other-provider").put("purpose", "search")
                .put("endpointHost", host).put("endpointId", endpointRef.id)
                .put("endpointRevision", 1).put("revision", 1).put("secret", "other-secret")
            storage.values["search.credential.v1.${credentialRef.id}"] = cipher().seal(swapped.toString())
            val outcome = resolution.search!!.service.search(SearchRequest("mismatch", 3), call(resolution))
            assertTrue(outcome is SearchOutcome.Failure)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun voiceKeyOnlyCannotEnableSearchAndSendsNothing() {
        FixtureHttp().use { http ->
            val storage = MapStorage()
            storage.values["settings.device.v1"] = JSONObject().put("apiKey", voiceSentinel).toString()
            val resolution = resolver(settings(storage), listOf(factory(http))).resolve(request())
            assertEquals(CapabilityReason.MISSING_BINDING, resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNull(resolution.search)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun unsupportedProviderNeverFallsBackToDeepSeek() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl, provider = "legacy-deepseek")
            val resolution = resolver(settings, listOf(factory(http))).resolve(request())
            assertEquals(CapabilityReason.PROVIDER_UNSUPPORTED,
                resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNull(resolution.search)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun knownButUninstalledProviderIsExplicit() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl)
            val resolution = CapabilityResolver(settings,
                SearchProviderRegistry(emptyList(), setOf(providerId)),
                CapabilityAccess(compiled = { _, _ -> true }), { emptySet() }).resolve(request())
            assertEquals(CapabilityReason.PROVIDER_NOT_INSTALLED,
                resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNull(resolution.search)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun missingCredentialIsUnavailableWithoutHttp() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl, withCredential = false)
            val resolution = resolver(settings, listOf(factory(http))).resolve(request())
            assertEquals(CapabilityReason.MISSING_CREDENTIAL,
                resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNull(resolution.search)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun missingEndpointRecordIsEndpointUnboundWithoutHttp() {
        FixtureHttp().use { http ->
            val settings = settings()
            settings.putBinding(SearchBinding("default", true, providerId, endpointRef, null, 1))
            val resolution = resolver(settings, listOf(factory(http))).resolve(request())
            assertEquals(CapabilityReason.ENDPOINT_UNBOUND,
                resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNull(resolution.search)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun disabledBySettingAndRoleAndPhaseReasonsAreDistinct() {
        FixtureHttp().use { http ->
            val disabled = settings()
            seed(disabled, http.baseUrl, enabled = false)
            assertEquals(CapabilityReason.DISABLED_BY_SETTING,
                resolver(disabled, listOf(factory(http))).resolve(request())
                    .effective.reasonFor(CapabilityId.WEB_SEARCH))

            val enabled = settings()
            seed(enabled, http.baseUrl)
            val production = CapabilityAccess()
            assertEquals(CapabilityReason.ROLE_NOT_SUPPORTED,
                CapabilityResolver(enabled, SearchProviderRegistry(listOf(factory(http))), production,
                    { emptySet() }).resolve(request(actor = CapabilityActor.ASSISTANT))
                    .effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertEquals(CapabilityReason.PHASE_NOT_SUPPORTED,
                CapabilityResolver(enabled, SearchProviderRegistry(listOf(factory(http))), production,
                    { emptySet() }).resolve(request(phase = CapabilityPhase.PLAN))
                    .effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun workspaceRevocationBeforeSendIsPermissionDeniedAndSendsNothing() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl)
            val denied = mutableSetOf<String>()
            val resolution = resolver(settings, listOf(factory(http)), denied = { denied }).resolve(request())
            assertEquals(CapabilityReason.READY, resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            denied += CapabilityId.WEB_SEARCH.wire

            val outcome = resolution.search!!.service.search(SearchRequest("fixture", 3), call(resolution))
            assertTrue(outcome is SearchOutcome.Failure)
            assertEquals(SearchFailureCode.PERMISSION_DENIED, (outcome as SearchOutcome.Failure).code)
            assertFalse(outcome.requestSent)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun unreadableWorkspacePolicyFailsClosedWithoutHttp() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl)
            val resolution = resolver(settings, listOf(factory(http)),
                denied = { throw IllegalStateException("workspace policy unreadable") }).resolve(request())
            assertEquals(CapabilityReason.DENIED_BY_WORKSPACE,
                resolution.effective.reasonFor(CapabilityId.WEB_SEARCH))
            assertNull(resolution.search)
            assertEquals(0, http.requests.size)
        }
    }

    @Test fun keyRotationWithSameReferencesMakesTheOldHandleSendZeroHttp() {
        FixtureHttp().use { http ->
            http.response = { 200 to """{"results":[]}""" }
            val storage = MapStorage()
            val settings = settings(storage)
            seed(settings, http.baseUrl)
            val oldRequest = request(callId = "call-old")
            val old = resolver(settings, listOf(factory(http))).resolve(oldRequest)
            val oldVersion = old.effective.bindingVersion!!
            val bindingRevision = settings.bindingFor(CapabilityActor.WORKER)!!.revision

            settings.rotateCredential(credentialRef, "ROTATED_SEARCH_SENTINEL", expectedRevision = 1)
            assertEquals("The binding revision is intentionally unchanged", bindingRevision,
                settings.bindingFor(CapabilityActor.WORKER)!!.revision)

            val stale = old.search!!.service.search(SearchRequest("stale", 3), call(old, callId = "call-old"))
            assertTrue(stale is SearchOutcome.Failure)
            assertEquals(SearchFailureCode.BINDING_CHANGED, (stale as SearchOutcome.Failure).code)
            assertEquals(0, http.requests.size)

            val fresh = resolver(settings, listOf(factory(http))).resolve(request(callId = "call-new"))
            assertNotEquals(oldVersion, fresh.effective.bindingVersion)
            val outcome = fresh.search!!.service.search(SearchRequest("fresh", 3), call(fresh, callId = "call-new"))
            assertTrue(outcome is SearchOutcome.Empty)
            assertEquals(1, http.requests.size)
            assertEquals("Bearer ROTATED_SEARCH_SENTINEL", http.requests.single().authorization)
        }
    }

    @Test fun endpointRotationWithSameReferencesMakesTheOldHandleSendZeroHttp() {
        FixtureHttp().use { oldServer ->
            FixtureHttp().use { newServer ->
                val settings = settings()
                seed(settings, oldServer.baseUrl)
                val old = resolver(settings, listOf(factory(oldServer))).resolve(request(callId = "call-old"))
                settings.rotateEndpoint(endpointRef, newServer.baseUrl, expectedRevision = 1)

                val stale = old.search!!.service.search(SearchRequest("stale", 3), call(old, callId = "call-old"))
                assertTrue(stale is SearchOutcome.Failure)
                assertEquals(SearchFailureCode.BINDING_CHANGED, (stale as SearchOutcome.Failure).code)
                assertEquals(0, oldServer.requests.size)

                val current = resolver(settings, listOf(factory(newServer))).resolve(request(callId = "call-new"))
                assertEquals(CapabilityReason.CREDENTIAL_INCOMPATIBLE,
                    current.effective.reasonFor(CapabilityId.WEB_SEARCH))
                assertEquals(0, newServer.requests.size)
            }
        }
    }

    @Test fun unrelatedVoiceSettingChangeDoesNotInvalidateTheBoundHandle() {
        FixtureHttp().use { http ->
            http.response = { 200 to """{"results":[]}""" }
            val storage = MapStorage()
            val settings = settings(storage)
            seed(settings, http.baseUrl)
            val resolution = resolver(settings, listOf(factory(http))).resolve(request())
            storage.values["settings.device.v1"] = JSONObject().put("apiKey", "voice-changed").toString()
            val outcome = resolution.search!!.service.search(SearchRequest("still works", 3), call(resolution))
            assertTrue(outcome is SearchOutcome.Empty)
            assertEquals(1, http.requests.size)
            assertEquals("Bearer $searchSentinel", http.requests.single().authorization)
        }
    }

    @Test fun emptyResultsAndProtocolErrorsAndAuthErrorsAreDistinct() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl)
            val resolver = resolver(settings, listOf(factory(http)))

            http.response = { 200 to """{"results":[]}""" }
            val empty = resolver.resolve(request(callId = "call-empty"))
            assertTrue(empty.search!!.service.search(SearchRequest("empty", 3), call(empty, callId = "call-empty"))
                is SearchOutcome.Empty)

            http.response = { 200 to """{"results":"not-an-array"}""" }
            val protocol = resolver.resolve(request(callId = "call-protocol"))
            val protocolOutcome = protocol.search!!.service.search(SearchRequest("bad", 3),
                call(protocol, callId = "call-protocol"))
            assertTrue(protocolOutcome is SearchOutcome.Failure)
            assertEquals(SearchFailureCode.INVALID_RESPONSE, (protocolOutcome as SearchOutcome.Failure).code)

            http.response = { 401 to """{"error":{"message":"fixture denied"}}""" }
            val auth = resolver.resolve(request(callId = "call-auth"))
            val authOutcome = auth.search!!.service.search(SearchRequest("auth", 3), call(auth, callId = "call-auth"))
            assertTrue(authOutcome is SearchOutcome.Failure)
            assertEquals(SearchFailureCode.AUTH_FAILED, (authOutcome as SearchOutcome.Failure).code)
            assertTrue(authOutcome.requestSent)
            assertEquals(3, http.requests.size)
        }
    }

    @Test fun cancellationAfterSendRecordsProgressAndNeverClaimsRemoteWithdrawal() {
        FixtureHttp().use { http ->
            val settings = settings()
            seed(settings, http.baseUrl)
            val cancellation = CancelSignal()
            val fixture = factory(http)
            fixture.respond = { binding, _ ->
                binding.progress(SearchSendProgress().sent(42).responding())
                binding.cancellation?.cancel()
                throw CancellationException("fixture cancelled after send")
            }
            val resolution = resolver(settings, listOf(fixture))
                .resolve(request(cancellation = cancellation))
            val outcome = resolution.search!!.service.search(SearchRequest("cancel", 3),
                call(resolution, cancellation = cancellation))
            assertTrue(outcome is SearchOutcome.Failure)
            val failure = outcome as SearchOutcome.Failure
            assertEquals(SearchFailureCode.CANCELLED, failure.code)
            assertTrue("The request had actually been sent", failure.requestSent)
            assertTrue(failure.progress.responseStarted)
            assertFalse("A sent request is not withdrawn remotely", failure.progress.remoteWithdrawal)
        }
    }
}
