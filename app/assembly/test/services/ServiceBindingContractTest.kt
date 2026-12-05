package com.mindtravel.reduction.app.assembly.services

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Behavioral contract; a missing production adapter is explicit unimplemented RED, never a skip. */
class ServiceBindingContractTest {
    @get:Rule val temporary = TemporaryFolder()

    private val time = AtomicLong(1_796_000_000_000L)
    private val host = HostAuthority()
    private val backendCalls = mutableListOf<ProviderCall>()
    private val credentialReads = mutableListOf<CredentialReadObservation>()
    private val localToolCalls = AtomicInteger()
    private val intentSequence = AtomicLong()
    private var backendAction: ((ProviderCall) -> BackendReply)? = null
    private lateinit var driver: ServiceBindingContractDriver
    private val sessions = mutableListOf<BoundServiceSession>()
    private val providerIds = ServiceKind.entries.associateWith { "fixture-" + it.id.replace('.', '-') }
    private val references = ServiceKind.entries.associateWith { "credential/" + it.id.replace('.', '-') }
    private val secrets = ServiceKind.entries.associateWith { "synthetic-" + it.id.replace('.', '-') + "-secret-8736" }

    @Before fun openRealSutDriver() {
        val fixtures = ServiceFixtures(
            ServiceKind.entries.map { ProviderDefinition(providerIds.getValue(it), setOf(it)) } +
                ProviderDefinition("fixture-second-model", setOf(ServiceKind.MODEL_ORCHESTRATOR)) +
                ProviderDefinition("fixture-second-search", setOf(ServiceKind.SEARCH)) +
                ProviderDefinition("fixture-public-search", setOf(ServiceKind.SEARCH), CredentialRequirement.NONE),
            ProviderBackend { request ->
                backendCalls += request
                time.addAndGet(41)
                backendAction?.invoke(request) ?: BackendReply()
            },
            ContractClock(time::get), host,
            CredentialReadProbe { credentialReads += it },
            ToolProbe { localToolCalls.incrementAndGet(); "observed local tool result" }
        )
        driver = ProductionServiceBindingDriver.open(temporary.newFolder("service-sut"), fixtures)
        assertEquals("A valid positive-control host scope is required", host.current.libraryId, driver.snapshot().libraryId)
        assertEquals(setOf("assistant", "orchestrator", "worker"), driver.snapshot().modelRoleRevisions.keys)
        ServiceKind.entries.forEach { assertFalse(driver.snapshot().bindingRevisions.getValue(it).isBlank()) }
    }

    @After fun closeRealResources() {
        var first: Throwable? = null
        sessions.asReversed().forEach { try { it.close() } catch (failure: Throwable) { if (first == null) first = failure } }
        if (::driver.isInitialized) try { driver.close() } catch (failure: Throwable) { if (first == null) first = failure }
        first?.let { throw it }
    }

    private fun accepted(change: ConfigurationChange): ConfigurationSnapshot {
        val result = driver.configure(change)
        assertTrue("Valid fixture configuration must be accepted: " + result.reason, result.accepted)
        assertNull(result.reason)
        assertEquals(result.snapshot, driver.snapshot())
        return result.snapshot
    }

    private fun configure(kind: ServiceKind, provider: String = providerIds.getValue(kind),
                          reference: String = references.getValue(kind), secret: String = secrets.getValue(kind),
                          endpoint: String = "https://" + provider + ".invalid/v1"): ConfigurationSnapshot {
        putCredential(kind, reference, secret, provider, endpoint)
        return save(kind, BindingDraft(provider, endpoint, reference, model = if (kind == ServiceKind.MODEL_ORCHESTRATOR) "fixture-model" else null))
    }

    private fun putCredential(kind: ServiceKind, reference: String, secret: String,
                              provider: String = providerIds.getValue(kind),
                              endpoint: String = "https://" + provider + ".invalid/v1") =
        accepted(ConfigurationChange.PutCredential(reference, secret, kind, provider, endpoint))

    private fun save(kind: ServiceKind, value: BindingDraft): ConfigurationSnapshot =
        accepted(ConfigurationChange.SaveBinding(kind, value, driver.snapshot().bindingRevisions.getValue(kind)))

    private fun bind(): BoundServiceSession = driver.bind(CallerContext.ToolAccess(host.current, driver.snapshot())).also(sessions::add)
    private fun retire(session: BoundServiceSession) {
        session.close()
        sessions.remove(session)
    }
    private fun advanceAttempt() {
        val next = host.current.generation + 1
        host.current = host.current.copy(attemptId = "attempt-" + next, generation = next)
    }
    private fun freshAfter(old: BoundServiceSession): BoundServiceSession {
        retire(old)
        advanceAttempt()
        return bind()
    }
    private fun userSession(kind: ServiceKind): BoundServiceSession {
        val action = when (kind) {
            ServiceKind.ASR -> UserIntentAction.RECORD_FOR_ASR
            ServiceKind.TTS -> UserIntentAction.PREVIEW_TTS
            else -> error("This direct-user fixture only covers recording and preview")
        }
        val generation = intentSequence.incrementAndGet()
        val lease = UserIntentLease("intent-" + kind.id + "-" + generation, action, generation, driver.snapshot().libraryId)
        host.userIntent = lease
        return driver.bind(CallerContext.UserIntent(lease, driver.snapshot())).also(sessions::add)
    }

    private fun call(session: BoundServiceSession, kind: ServiceKind, id: String, input: String = "public fixture query") =
        session.invoke(ServiceRequest.Call(kind, input, id))
    private fun ok(outcome: ServiceOutcome) {
        assertEquals(outcome.text, OutcomeStatus.SUCCEEDED, outcome.status)
        assertNull(outcome.reason)
        assertNull(outcome.errorCode)
    }
    private fun refused(outcome: ServiceOutcome, vararg reasons: FailureReason) {
        assertEquals("Rejection must be an explicit result", OutcomeStatus.FAILED, outcome.status)
        assertNotNull("Missing rejection reason", outcome.reason)
        assertTrue("Wrong reason: " + outcome.reason, outcome.reason in reasons)
    }
    private fun noCallDuring(operation: () -> Unit) {
        val count = backendCalls.size
        operation()
        assertEquals("Rejected call touched a provider", count, backendCalls.size)
    }
    private fun event(id: String): ServiceAuditEvent =
        driver.audit().events.filter { it.requestId == id }.let {
            assertEquals("One actual service receipt required for " + id, 1, it.size)
            it.single()
        }
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun assertNoSecret(text: String, additional: List<String> = emptyList()) {
        (secrets.values + additional).forEach { assertFalse("A synthetic service credential leaked", text.contains(it)) }
    }

    @Test fun fiveCapabilitiesUseTheirExplicitProviderEndpointAndCredential() {
        ServiceKind.entries.forEach { configure(it) }
        val session = bind()
        ServiceKind.entries.forEach { kind ->
            val selected = if (kind in setOf(ServiceKind.ASR, ServiceKind.TTS)) userSession(kind) else session
            ok(call(selected, kind, "independent-" + kind.name))
        }
        assertEquals(5, backendCalls.size)
        ServiceKind.entries.forEach { kind ->
            val actual = backendCalls.single { it.kind == kind }
            assertEquals(providerIds.getValue(kind), actual.provider)
            assertEquals("https://" + providerIds.getValue(kind) + ".invalid/v1", actual.endpoint)
            assertEquals(secrets.getValue(kind), actual.credentialUsed)
        }
        assertNoSecret(driver.audit().serializedRecords)
    }

    @Test fun legacyVoiceKeyNeverMakesUnconfiguredSearchAvailable() {
        val legacy = "synthetic-legacy-voice-only-9372"
        accepted(ConfigurationChange.ImportLegacyVoiceKey(legacy))
        assertTrue(driver.snapshot().legacyVoiceKeyPresent)
        val old = bind()
        noCallDuring {
            refused(call(old, ServiceKind.SEARCH, "voice-is-not-search"),
                FailureReason.NOT_CONFIGURED, FailureReason.MISSING_CREDENTIAL)
        }
        configure(ServiceKind.SEARCH)
        noCallDuring {
            refused(call(old, ServiceKind.SEARCH, "old-object-no-new-permission"),
                FailureReason.CONTEXT_INVALIDATED, FailureReason.NOT_CONFIGURED)
        }
        ok(call(freshAfter(old), ServiceKind.SEARCH, "explicit-search-positive"))
        assertEquals(secrets.getValue(ServiceKind.SEARCH), backendCalls.single().credentialUsed)
        assertFalse(backendCalls.any { it.credentialUsed == legacy })
        assertNoSecret(driver.audit().serializedRecords, listOf(legacy))
    }

    @Test fun changingModelProviderDoesNotRewriteOrBorrowSearchCredentials() {
        configure(ServiceKind.MODEL_ORCHESTRATOR)
        configure(ServiceKind.SEARCH)
        val searchBefore = driver.snapshot().bindings.getValue(ServiceKind.SEARCH)
        val roleBefore = driver.snapshot().modelRoleRevisions
        configure(ServiceKind.MODEL_ORCHESTRATOR, "fixture-second-model", "credential/model-two", "synthetic-model-two-6931")
        assertEquals(searchBefore, driver.snapshot().bindings.getValue(ServiceKind.SEARCH))
        for (role in listOf("assistant", "worker")) assertEquals(roleBefore[role], driver.snapshot().modelRoleRevisions[role])
        val session = bind()
        ok(call(session, ServiceKind.MODEL_ORCHESTRATOR, "new-model"))
        ok(call(session, ServiceKind.SEARCH, "unchanged-search"))
        assertEquals("fixture-second-model", backendCalls.first().provider)
        assertEquals("synthetic-model-two-6931", backendCalls.first().credentialUsed)
        assertEquals(providerIds.getValue(ServiceKind.SEARCH), backendCalls.last().provider)
        assertEquals(secrets.getValue(ServiceKind.SEARCH), backendCalls.last().credentialUsed)
    }

    @Test fun staleSaveCannotSpliceEndpointCredentialAndRevision() {
        configure(ServiceKind.SEARCH)
        putCredential(ServiceKind.SEARCH, "credential/search-two", "synthetic-search-two-9823",
            endpoint = "https://search-new.invalid/v2")
        putCredential(ServiceKind.SEARCH, "credential/search-three", "synthetic-search-three-4589",
            provider = "fixture-second-search", endpoint = "https://uncommitted.invalid/v3")
        val original = driver.snapshot()
        val next = BindingDraft(providerIds.getValue(ServiceKind.SEARCH), "https://search-new.invalid/v2", "credential/search-two")
        save(ServiceKind.SEARCH, next)
        val committed = driver.snapshot()
        val stale = driver.configure(ConfigurationChange.SaveBinding(ServiceKind.SEARCH,
            BindingDraft("fixture-second-search", "https://uncommitted.invalid/v3", "credential/search-three"),
            original.bindingRevisions.getValue(ServiceKind.SEARCH)))
        assertFalse(stale.accepted)
        assertEquals(FailureReason.REVISION_CONFLICT, stale.reason)
        assertEquals(committed, driver.snapshot())
        ok(call(bind(), ServiceKind.SEARCH, "atomic-save"))
        val actual = backendCalls.single()
        assertEquals(next.endpoint, actual.endpoint)
        assertEquals(next.provider, actual.provider)
        assertEquals("synthetic-search-two-9823", actual.credentialUsed)
        assertNotEquals(original.bindingRevisions.getValue(ServiceKind.SEARCH),
            committed.bindingRevisions.getValue(ServiceKind.SEARCH))
    }

    @Test fun credentialABAInvalidatesTheOldAttemptEvenWhenSecretBytesMatchAgain() {
        configure(ServiceKind.SEARCH)
        val original = driver.snapshot()
        val old = bind()
        val originalHost = host.current
        putCredential(ServiceKind.SEARCH, references.getValue(ServiceKind.SEARCH), "synthetic-rotation-B")
        putCredential(ServiceKind.SEARCH, references.getValue(ServiceKind.SEARCH), secrets.getValue(ServiceKind.SEARCH))
        assertNotEquals(original.bindingRevisions.getValue(ServiceKind.SEARCH),
            driver.snapshot().bindingRevisions.getValue(ServiceKind.SEARCH))
        assertEquals("ABA must be detected without changing the authoritative attempt", originalHost, host.current)
        noCallDuring { refused(call(old, ServiceKind.SEARCH, "credential-aba"),
            FailureReason.CONTEXT_INVALIDATED) }
        ok(call(freshAfter(old), ServiceKind.SEARCH, "credential-aba-new-attempt"))
        assertEquals(secrets.getValue(ServiceKind.SEARCH), backendCalls.single().credentialUsed)
    }

    @Test fun endpointABAInvalidatesTheOldAttempt() {
        configure(ServiceKind.SEARCH)
        val alternate = BindingDraft(providerIds.getValue(ServiceKind.SEARCH),
            "https://alternate-search.invalid/v1", "credential/search-endpoint-b")
        putCredential(ServiceKind.SEARCH, requireNotNull(alternate.credentialRef), "synthetic-endpoint-b-key",
            provider = alternate.provider, endpoint = alternate.endpoint)
        val before = driver.snapshot().bindings.getValue(ServiceKind.SEARCH)
        val old = bind()
        val originalHost = host.current
        save(ServiceKind.SEARCH, alternate)
        save(ServiceKind.SEARCH, before.value)
        assertNotEquals(before.revision, driver.snapshot().bindings.getValue(ServiceKind.SEARCH).revision)
        assertEquals("Endpoint ABA must not be hidden behind a new attempt", originalHost, host.current)
        noCallDuring { refused(call(old, ServiceKind.SEARCH, "endpoint-aba"), FailureReason.CONTEXT_INVALIDATED) }
        ok(call(freshAfter(old), ServiceKind.SEARCH, "endpoint-aba-positive"))
        assertEquals(before.value.endpoint, backendCalls.single().endpoint)
        assertEquals(secrets.getValue(ServiceKind.SEARCH), backendCalls.single().credentialUsed)
    }

    @Test fun librarySwitchRejectsAnOldContextBeforeAnyProviderUse() {
        configure(ServiceKind.SEARCH)
        val old = bind()
        accepted(ConfigurationChange.SwitchLibrary("library-b"))
        host.current = host.current.copy(libraryId = "library-b")
        noCallDuring { refused(call(old, ServiceKind.SEARCH, "foreign-library"), FailureReason.CONTEXT_INVALIDATED) }
        configure(ServiceKind.SEARCH)
        ok(call(freshAfter(old), ServiceKind.SEARCH, "new-library-positive"))
        assertEquals("library-b", event("new-library-positive").libraryId)
    }

    @Test fun missingSearchCredentialDoesNotFallBackToAnyOtherServiceKey() {
        ServiceKind.entries.filter { it != ServiceKind.SEARCH }.forEach { configure(it) }
        val proposed = driver.configure(ConfigurationChange.SaveBinding(ServiceKind.SEARCH,
            BindingDraft(providerIds.getValue(ServiceKind.SEARCH), "https://fixture-search.invalid/v1", "missing-reference"),
            driver.snapshot().bindingRevisions.getValue(ServiceKind.SEARCH)))
        assertFalse("Saving an unknown credential reference must be refused", proposed.accepted)
        assertEquals(FailureReason.MISSING_CREDENTIAL, proposed.reason)
        val old = bind()
        noCallDuring { refused(call(old, ServiceKind.SEARCH, "missing-credential"),
            FailureReason.NOT_CONFIGURED, FailureReason.MISSING_CREDENTIAL) }
        configure(ServiceKind.SEARCH)
        ok(call(freshAfter(old), ServiceKind.SEARCH, "missing-credential-positive"))
        assertEquals(secrets.getValue(ServiceKind.SEARCH), backendCalls.single().credentialUsed)
    }

    @Test fun modelOnlyProviderCannotBeUsedAsSearchService() {
        configure(ServiceKind.MODEL_ORCHESTRATOR)
        val proposed = driver.configure(ConfigurationChange.SaveBinding(ServiceKind.SEARCH,
            BindingDraft(providerIds.getValue(ServiceKind.MODEL_ORCHESTRATOR), "https://fixture-model-orchestrator.invalid/v1", references.getValue(ServiceKind.MODEL_ORCHESTRATOR)),
            driver.snapshot().bindingRevisions.getValue(ServiceKind.SEARCH)))
        assertFalse("A model-only provider must not be saved as search", proposed.accepted)
        assertEquals(FailureReason.UNSUPPORTED_CAPABILITY, proposed.reason)
        val old = bind()
        noCallDuring { refused(call(old, ServiceKind.SEARCH, "unsupported-search"),
            FailureReason.NOT_CONFIGURED, FailureReason.UNSUPPORTED_CAPABILITY) }
        configure(ServiceKind.SEARCH)
        ok(call(freshAfter(old), ServiceKind.SEARCH, "supported-search-positive"))
        assertEquals(providerIds.getValue(ServiceKind.SEARCH), backendCalls.single().provider)
    }

    @Test fun emptySearchResultsAreSuccessfulInOutcomeAndActualAudit() {
        configure(ServiceKind.SEARCH)
        backendAction = { BackendReply(text = "empty fixture response", searchResults = emptyList()) }
        val response = call(bind(), ServiceKind.SEARCH, "empty-search", "no fixture matches")
        ok(response)
        assertEquals(0, response.resultCount)
        assertEquals(1, backendCalls.size)
        val audit = event("empty-search")
        assertEquals(OutcomeStatus.SUCCEEDED, audit.status)
        assertNull(audit.errorCode)
        assertEquals(0, audit.resultCount)
        assertEquals("no fixture matches", audit.query)
        assertEquals(digest(audit.digestMaterial), audit.contentDigest)
    }

    @Test fun searchReceiptBindsActualQueryProviderTimeDigestAndAuthorityWithoutSecrets() {
        ServiceKind.entries.forEach { configure(it) }
        val config = driver.snapshot()
        val start = time.get()
        val response = call(bind(), ServiceKind.SEARCH, "receipt-search", "  exact fixture query  ")
        ok(response)
        val wire = backendCalls.single()
        val audit = event("receipt-search")
        assertEquals("exact fixture query", wire.input)
        assertEquals(wire.input, audit.query)
        assertEquals(wire.provider, audit.provider)
        assertEquals(config.bindingRevisions.getValue(ServiceKind.SEARCH), audit.bindingRevision)
        assertEquals(start, audit.startedAtMillis)
        assertEquals(time.get(), audit.completedAtMillis)
        assertEquals(host.current.actor, audit.actor)
        assertEquals(PrincipalKind.TOOL_ACCESS, audit.principalKind)
        assertNull(audit.intentLeaseId)
        assertEquals(host.current.attemptId, audit.attemptId)
        assertEquals(host.current.libraryId, audit.libraryId)
        assertEquals(host.current.grantRevision, audit.grantRevision)
        assertEquals(config.revision, audit.configurationRevision)
        assertTrue(audit.digestMaterial.contains("https://evidence.invalid/item"))
        assertTrue(audit.digestMaterial.contains("observed summary"))
        assertEquals(digest(audit.digestMaterial), audit.contentDigest)
        assertNoSecret(response.text + driver.audit().serializedRecords)
    }

    @Test fun authenticationFailureIsNotSuccessfulAndDoesNotRetryOrLeakCredentials() {
        configure(ServiceKind.SEARCH)
        val secret = secrets.getValue(ServiceKind.SEARCH)
        backendAction = { BackendReply(401, "provider echoed " + secret, emptyList()) }
        val result = call(bind(), ServiceKind.SEARCH, "search-auth")
        refused(result, FailureReason.PROVIDER_AUTH)
        assertEquals("An auth failure must not silently retry with another key/provider", 1, backendCalls.size)
        assertEquals(OutcomeStatus.FAILED, event("search-auth").status)
        assertNotNull(event("search-auth").errorCode)
        assertNoSecret(result.text + driver.audit().serializedRecords)
    }

    @Test fun revocationDuringSearchWithholdsTheReturnedPrivateResult() {
        configure(ServiceKind.SEARCH)
        backendAction = {
            accepted(ConfigurationChange.DisableBinding(ServiceKind.SEARCH,
                driver.snapshot().bindingRevisions.getValue(ServiceKind.SEARCH)))
            BackendReply(text = "MUST_NOT_BE_DELIVERED_AFTER_REVOCATION")
        }
        val result = call(bind(), ServiceKind.SEARCH, "revoke-in-flight")
        refused(result, FailureReason.CONTEXT_INVALIDATED, FailureReason.PERMISSION, FailureReason.CANCELLED)
        assertEquals(1, backendCalls.size)
        assertFalse(result.text.contains("MUST_NOT_BE_DELIVERED_AFTER_REVOCATION"))
        assertEquals(OutcomeStatus.FAILED, event("revoke-in-flight").status)
    }

    @Test fun realtimeUsesItsOwnKeyAndRejectsOldEpochToolsBeforeExecution() {
        ServiceKind.entries.forEach { configure(it) }
        val session = bind()
        ok(call(session, ServiceKind.REALTIME, "realtime-open"))
        assertEquals(secrets.getValue(ServiceKind.REALTIME), backendCalls.single().credentialUsed)
        assertEquals(0, localToolCalls.get())
        refused(session.invoke(ServiceRequest.RealtimeTool(0, "stale-call", "{}", "old-epoch")),
            FailureReason.CONTEXT_INVALIDATED, FailureReason.PERMISSION)
        assertEquals(0, localToolCalls.get())
        ok(session.invoke(ServiceRequest.RealtimeTool(host.current.generation, "current-call", "{}", "current-epoch")))
        assertEquals(1, localToolCalls.get())
        host.current = host.current.copy(attemptId = "attempt-b", generation = 2)
        refused(session.invoke(ServiceRequest.RealtimeTool(1, "late-call", "{}", "late-old-attempt")),
            FailureReason.CONTEXT_INVALIDATED, FailureReason.PERMISSION)
        assertEquals(1, localToolCalls.get())
        assertNoSecret(driver.audit().serializedRecords)
    }

    @Test fun realtimeCredentialRotationInvalidatesOldToolsAndUsesNewKeyOnlyInNewContext() {
        configure(ServiceKind.REALTIME)
        val old = bind()
        ok(call(old, ServiceKind.REALTIME, "realtime-before-rotation"))
        val originalHost = host.current
        val nextSecret = "synthetic-new-realtime-key-3194"
        putCredential(ServiceKind.REALTIME, references.getValue(ServiceKind.REALTIME), nextSecret)
        assertEquals("Credential invalidation must precede the new attempt", originalHost, host.current)
        refused(old.invoke(ServiceRequest.RealtimeTool(1, "rotated-old-call", "{}", "realtime-revoked")),
            FailureReason.CONTEXT_INVALIDATED, FailureReason.PERMISSION)
        assertEquals(0, localToolCalls.get())
        val fresh = freshAfter(old)
        ok(call(fresh, ServiceKind.REALTIME, "realtime-after-rotation"))
        assertEquals(nextSecret, backendCalls.last().credentialUsed)
        ok(fresh.invoke(ServiceRequest.RealtimeTool(2, "new-call", "{}", "realtime-new-tool")))
        assertEquals(1, localToolCalls.get())
        assertNoSecret(driver.audit().serializedRecords, listOf(nextSecret))
    }

    @Test fun directUserRecordingAndPreviewUseHostIntentWithoutInventingAModelRole() {
        configure(ServiceKind.ASR)
        configure(ServiceKind.TTS)
        val recording = userSession(ServiceKind.ASR)
        val recordingLease = requireNotNull(host.userIntent)
        ok(call(recording, ServiceKind.ASR, "user-asr"))
        val preview = userSession(ServiceKind.TTS)
        val previewLease = requireNotNull(host.userIntent)
        ok(call(preview, ServiceKind.TTS, "user-tts-preview"))
        for ((id,lease) in listOf("user-asr" to recordingLease, "user-tts-preview" to previewLease)) {
            val record = event(id)
            assertEquals(PrincipalKind.USER_INTENT, record.principalKind)
            assertNull("Direct user action must not be audited as Orchestrator or Staff", record.actor)
            assertEquals(lease.id, record.intentLeaseId)
        }
        assertEquals(listOf(ServiceKind.ASR, ServiceKind.TTS), backendCalls.map { it.kind })
        assertEquals(secrets.getValue(ServiceKind.ASR), backendCalls[0].credentialUsed)
        assertEquals(secrets.getValue(ServiceKind.TTS), backendCalls[1].credentialUsed)
    }

    @Test fun cancelledUserIntentCannotAcquireASRAndCannotAuthorizeSearch() {
        configure(ServiceKind.ASR)
        configure(ServiceKind.SEARCH)
        val recording = userSession(ServiceKind.ASR)
        noCallDuring {
            refused(call(recording, ServiceKind.SEARCH, "user-lease-not-search"),
                FailureReason.PERMISSION, FailureReason.UNSUPPORTED_CAPABILITY)
        }
        host.userIntent = null
        noCallDuring { refused(call(recording, ServiceKind.ASR, "cancelled-user-lease"), FailureReason.CONTEXT_INVALIDATED) }
        retire(recording)
        ok(call(userSession(ServiceKind.ASR), ServiceKind.ASR, "new-user-lease-positive"))
    }

    @Test fun explicitNoCredentialProviderSucceedsWithoutReadingAnyKey() {
        configure(ServiceKind.SEARCH)
        val requiredSession = bind()
        ok(call(requiredSession, ServiceKind.SEARCH, "required-key-probe-positive"))
        assertTrue("The passive secret-read probe must observe the actual required-provider access",
            credentialReads.any { it.reference == references.getValue(ServiceKind.SEARCH) })
        retire(requiredSession)
        val readsBefore = credentialReads.size
        val callsBefore = backendCalls.size
        save(ServiceKind.SEARCH, BindingDraft("fixture-public-search", "https://public-search.invalid/v1", null))
        advanceAttempt()
        ok(call(bind(), ServiceKind.SEARCH, "no-credential-provider"))
        assertEquals("NONE must not read or resolve a fallback key", readsBefore, credentialReads.size)
        assertEquals(callsBefore + 1, backendCalls.size)
        assertEquals("fixture-public-search", backendCalls.last().provider)
        assertEquals("https://public-search.invalid/v1", backendCalls.last().endpoint)
        assertNull("NONE must omit the authentication credential", backendCalls.last().credentialUsed)
        assertEquals(OutcomeStatus.SUCCEEDED, event("no-credential-provider").status)
        assertNull(event("no-credential-provider").errorCode)
    }

}

