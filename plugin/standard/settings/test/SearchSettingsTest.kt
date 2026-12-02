package com.mindtravel.reduction.core.settings

import com.mindtravel.reduction.settings.storage.ProtectedSearchStorage
import com.mindtravel.reduction.settings.storage.ProtectedSearchTransaction
import com.mindtravel.reduction.settings.storage.SearchCredentialMetadata
import com.mindtravel.reduction.settings.storage.SearchCredentialRecord
import com.mindtravel.reduction.settings.storage.SearchEndpointRecord
import com.mindtravel.reduction.settings.storage.SearchSettings
import com.mindtravel.reduction.settings.storage.SearchSettingsException
import com.mindtravel.reduction.settings.storage.SearchSettingsSnapshot
import com.mindtravel.reduction.settings.storage.SettingsCipher

import com.mindtravel.reduction.capability.CapabilityActor
import com.mindtravel.reduction.capability.CapabilityReason
import com.mindtravel.reduction.search.SearchBinding
import com.mindtravel.reduction.search.SearchCredentialRef
import com.mindtravel.reduction.search.SearchEndpointRef
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class SearchSettingsTest {
    private val host = "desktop-fixture-host"
    private val endpointRef = SearchEndpointRef(host, "endpoint-main")
    private val credentialRef = SearchCredentialRef(host, "credential-main")
    private val provider = "fixture-search"
    private val searchSentinel = "SEARCH_SENTINEL_DO_NOT_LEAK"
    private val voiceSentinel = "VOICE_SENTINEL_NOT_FOR_SEARCH"

    private class MemoryStorage : ProtectedSearchStorage {
        val values = linkedMapOf<String, String?>()
        private val lock = Any()
        override fun <T> transaction(work: ProtectedSearchTransaction.() -> T): T = synchronized(lock) {
            val before = LinkedHashMap(values)
            try {
                work(object : ProtectedSearchTransaction {
                    override fun read(key: String): String? = values[key]
                    override fun write(key: String, value: String?) {
                        if (value == null) values.remove(key) else values[key] = value
                    }
                })
            } catch (failure: Throwable) {
                values.clear()
                values.putAll(before)
                throw failure
            }
        }
    }

    private fun cipher(salt: Int = 3) = SettingsCipher(SecretKeySpec(ByteArray(32) { (it + salt).toByte() }, "AES"))

    private fun bindAll(settings: SearchSettings, secret: String = searchSentinel): SearchSettingsSnapshot {
        settings.putEndpoint(SearchEndpointRecord(endpointRef, provider, "http://127.0.0.1:9", 1))
        settings.putCredential(SearchCredentialRecord(credentialRef, provider, "search", endpointRef, 1, 1, secret))
        return settings.putBinding(SearchBinding("default", true, provider, endpointRef, credentialRef, 1))
    }

    private fun metaJson(providerValue: String = provider, purposeValue: String = "search", revision: Long = 1) =
        SearchCredentialMetadata(credentialRef, providerValue, purposeValue, endpointRef, 1, revision).metaJson().toString()

    @Test fun legalBindingRoundTripsWithoutSecretOrEndpointInSafeSnapshot() {
        val storage = MemoryStorage()
        val key = cipher()
        val settings = SearchSettings(storage, key, host)
        bindAll(settings)

        val reopened = SearchSettings(storage, key, host)
        val snapshot = reopened.snapshot()
        val binding = snapshot.bindingFor(CapabilityActor.STAFF)
        assertNotNull(binding)
        assertEquals(provider, binding!!.providerId)
        assertEquals(endpointRef, binding.endpointRef)
        assertEquals(credentialRef, binding.credentialRef)
        val safe = snapshot.toSafeJson().toString()
        assertFalse("safe snapshot must not contain the secret", safe.contains(searchSentinel))
        assertFalse("safe snapshot must not contain the private endpoint", safe.contains("127.0.0.1"))

        val lease = reopened.lease("default", provider, "fixture-v1", true, "search",
            "AUTH_GEN", "WORKSPACE_GEN")
        assertEquals(CapabilityReason.READY, lease.inspection.reason)
        assertEquals(searchSentinel, lease.secret)
        assertEquals(credentialRef, lease.inspection.credential!!.ref)
        assertEquals(1L, lease.inspection.credential!!.revision)
        assertTrue(lease.inspection.version!!.token.isNotBlank())
    }

    @Test fun voiceKeyOnlyDoesNotCreateOrReuseASearchBinding() {
        val storage = MemoryStorage()
        storage.values["settings.device.v1"] = JSONObject().put("apiKey", voiceSentinel).toString()
        val settings = SearchSettings(storage, cipher(), host)
        assertNull(settings.bindingFor(CapabilityActor.STAFF))
        assertTrue(settings.snapshot().configuration.bindings.isEmpty())
        val lease = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WORKSPACE")
        assertEquals(CapabilityReason.MISSING_BINDING, lease.inspection.reason)
        assertNull(lease.secret)
    }

    @Test fun missingCredentialIsStructuredAndHasNoSecret() {
        val settings = SearchSettings(MemoryStorage(), cipher(), host)
        settings.putEndpoint(SearchEndpointRecord(endpointRef, provider, "http://127.0.0.1:9", 1))
        settings.putBinding(SearchBinding("default", true, provider, endpointRef, null, 1))
        val lease = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WORKSPACE")
        assertEquals(CapabilityReason.MISSING_CREDENTIAL, lease.inspection.reason)
        assertNull(lease.secret)
    }

    @Test fun hostScopedCredentialCannotBeReplacedBySameIdFromAnotherHost() {
        val storage = MemoryStorage()
        val key = cipher()
        val settings = SearchSettings(storage, key, host)
        settings.putEndpoint(SearchEndpointRecord(endpointRef, provider, "http://127.0.0.1:9", 1))
        settings.putBinding(SearchBinding("default", true, provider, endpointRef, credentialRef, 1))
        val foreign = JSONObject().put("version", 1).put("hostId", "other-host")
            .put("id", credentialRef.id).put("providerId", provider).put("purpose", "search")
            .put("endpointHost", host).put("endpointId", endpointRef.id)
            .put("endpointRevision", 1).put("revision", 1).put("secret", voiceSentinel)
        storage.values["search.credential.v1.${credentialRef.id}"] = key.seal(foreign.toString())
        storage.values["search.credential-meta.v1.${credentialRef.id}"] = JSONObject()
            .put("ref", JSONObject().put("hostId", "other-host").put("id", credentialRef.id))
            .put("providerId", provider).put("purpose", "search")
            .put("endpointRef", JSONObject().put("hostId", host).put("id", endpointRef.id))
            .put("endpointRevision", 1).put("revision", 1).toString()

        val lease = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WORKSPACE")
        assertEquals(CapabilityReason.MISSING_CREDENTIAL, lease.inspection.reason)
        assertNull(lease.secret)
        assertFalse(settings.snapshot().toSafeJson().toString().contains(voiceSentinel))
    }

    @Test fun incompatibleCredentialPurposeOrProviderIsRejected() {
        val storage = MemoryStorage()
        val key = cipher()
        val settings = SearchSettings(storage, key, host)
        settings.putEndpoint(SearchEndpointRecord(endpointRef, provider, "http://127.0.0.1:9", 1))
        settings.putBinding(SearchBinding("default", true, provider, endpointRef, credentialRef, 1))
        val voicePurpose = JSONObject().put("version", 1).put("hostId", host)
            .put("id", credentialRef.id).put("providerId", provider).put("purpose", "voice")
            .put("endpointHost", host).put("endpointId", endpointRef.id)
            .put("endpointRevision", 1).put("revision", 1).put("secret", voiceSentinel)
        storage.values["search.credential.v1.${credentialRef.id}"] = key.seal(voicePurpose.toString())
        storage.values["search.credential-meta.v1.${credentialRef.id}"] = metaJson(purposeValue = "voice")
        assertEquals(CapabilityReason.CREDENTIAL_INCOMPATIBLE,
            settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS").inspection.reason)

        val wrongProvider = JSONObject(voicePurpose.toString()).put("purpose", "search").put("providerId", "other-provider")
        storage.values["search.credential.v1.${credentialRef.id}"] = key.seal(wrongProvider.toString())
        storage.values["search.credential-meta.v1.${credentialRef.id}"] = metaJson(providerValue = "other-provider")
        val lease = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(CapabilityReason.CREDENTIAL_INCOMPATIBLE, lease.inspection.reason)
        assertNull(lease.secret)
    }

    @Test fun sealedCredentialMustMatchApprovedMetadataBeforeReveal() {
        val storage = MemoryStorage()
        val key = cipher()
        val settings = SearchSettings(storage, key, host)
        bindAll(settings)
        val approved = settings.credentialMetadata(credentialRef)!!
        val swapped = JSONObject().put("version", 1).put("hostId", host)
            .put("id", credentialRef.id).put("providerId", "other-provider").put("purpose", "search")
            .put("endpointHost", host).put("endpointId", endpointRef.id)
            .put("endpointRevision", 1).put("revision", approved.revision).put("secret", voiceSentinel)
        storage.values["search.credential.v1.${credentialRef.id}"] = key.seal(swapped.toString())
        try {
            settings.revealSecret(approved)
            throw AssertionError("swapped sealed record must not reveal a secret")
        } catch (_: SearchSettingsException) {
        }
        assertFalse(storage.values.getValue("search.credential.v1.${credentialRef.id}").orEmpty().contains(voiceSentinel))
    }

    @Test fun endpointRotationInvalidatesTheOldCredentialUntilExplicitReauthorisation() {
        val settings = SearchSettings(MemoryStorage(), cipher(), host)
        bindAll(settings)
        val first = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(CapabilityReason.READY, first.inspection.reason)

        settings.rotateEndpoint(endpointRef, "http://127.0.0.1:10", expectedRevision = 1)
        val afterRotation = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(CapabilityReason.CREDENTIAL_INCOMPATIBLE, afterRotation.inspection.reason)
        assertNull(afterRotation.secret)

        settings.putCredential(SearchCredentialRecord(credentialRef, provider, "search", endpointRef, 2, 2,
            searchSentinel), expectedRevision = 1)
        val reauthorised = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(CapabilityReason.READY, reauthorised.inspection.reason)
        assertEquals(searchSentinel, reauthorised.secret)
    }

    @Test fun keyRotationKeepsReferenceAndBindingRevisionButChangesVersionAndSecret() {
        val settings = SearchSettings(MemoryStorage(), cipher(), host)
        bindAll(settings)
        val before = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        val bindingBefore = settings.bindingFor(CapabilityActor.STAFF)!!
        val nextSecret = "ROTATED_SEARCH_SENTINEL"
        settings.rotateCredential(credentialRef, nextSecret, expectedRevision = 1)
        val bindingAfter = settings.bindingFor(CapabilityActor.STAFF)!!
        val after = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")

        assertEquals("The binding revision and reference stay unchanged", bindingBefore.revision, bindingAfter.revision)
        assertEquals(bindingBefore.credentialRef, bindingAfter.credentialRef)
        assertEquals(nextSecret, after.secret)
        assertNotEquals(before.inspection.version!!.token, after.inspection.version!!.token)
        assertEquals(2L, after.inspection.credential!!.revision)
    }

    @Test fun endpointAbaDoesNotRestoreTheOldCredentialOrVersion() {
        val settings = SearchSettings(MemoryStorage(), cipher(), host)
        bindAll(settings)
        val first = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        val firstToken = first.inspection.version!!.token
        settings.rotateEndpoint(endpointRef, "http://127.0.0.1:10", expectedRevision = 1)
        settings.rotateEndpoint(endpointRef, "http://127.0.0.1:9", expectedRevision = 2)
        val afterAba = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(CapabilityReason.CREDENTIAL_INCOMPATIBLE, afterAba.inspection.reason)
        assertNull(afterAba.secret)
        assertNull("An incompatible local epoch has no current version", afterAba.inspection.version)

        settings.putCredential(SearchCredentialRecord(credentialRef, provider, "search", endpointRef, 3, 2,
            searchSentinel), expectedRevision = 1)
        val reauthorised = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(CapabilityReason.READY, reauthorised.inspection.reason)
        assertNotEquals("Returning to the same URL must still be a new endpoint revision", firstToken,
            reauthorised.inspection.version!!.token)
    }

    @Test fun unrelatedVoiceSettingChangesDoNotChangeTheSearchVersion() {
        val storage = MemoryStorage()
        val settings = SearchSettings(storage, cipher(), host)
        bindAll(settings)
        val before = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        storage.values["settings.device.v1"] = JSONObject().put("apiKey", "voice-changed").toString()
        val after = settings.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS")
        assertEquals(before.inspection.version!!.token, after.inspection.version!!.token)
        assertEquals(searchSentinel, after.secret)
    }

    @Test fun explicitDisableIsNotOverwrittenByReadingAgain() {
        val storage = MemoryStorage()
        val settings = SearchSettings(storage, cipher(), host)
        bindAll(settings)
        settings.setEnabled("default", false, expectedBindingRevision = 1)
        val reopened = SearchSettings(storage, cipher(), host)
        assertEquals(CapabilityReason.DISABLED_BY_SETTING,
            reopened.lease("default", provider, "fixture-v1", true, "search", "AUTH", "WS").inspection.reason)
        assertFalse(reopened.snapshot().bindingFor(CapabilityActor.STAFF)!!.enabled)
    }

    @Test fun unknownFieldsFailClosedAndKeepTheOriginalRecord() {
        val storage = MemoryStorage()
        val key = cipher()
        val settings = SearchSettings(storage, key, host)
        val bad = JSONObject().put("version", 1).put("hostId", host).put("revision", 0)
            .put("defaultBindingId", JSONObject.NULL).put("overrides", JSONObject())
            .put("bindings", org.json.JSONArray()).put("unexpected", "keep-original")
        storage.values["search.settings.v1"] = key.seal(bad.toString())
        val original = storage.values["search.settings.v1"]

        val failure = runCatching { settings.snapshot() }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("The original record is preserved", original, storage.values["search.settings.v1"])
    }
}
