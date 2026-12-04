package com.mindtravel.reduction.app.assembly.toolaccess

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Comparator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Fixed behavior contracts for docs/plugin/harness/tool-access.md (TA/TC), not a policy implementation. */
class ToolAccessContractTest {
    @Test fun allowedRolesHaveRealEffectAndAuditPositiveControls() {
        for (actor in listOf("ASSISTANT", "ORCHESTRATOR", "WORKER")) fixture(actor) { f ->
            f.compose(lookup())
            val session = f.bind()
            val call = call("positive-$actor")
            assertEquals(setOf(LOOKUP), session.ids())
            f.succeeds(session.invoke(call), call)
            assertEquals(actor, f.effects.single().host.actor)
            val row = f.driver.audit().records.single { it.callId == call.id }
            assertEquals(actor, row.actor)
            assertEquals(f.authority.current.host.attemptId, row.attemptId)
            assertEquals(AccessEffectState.COMMITTED, row.effect)
        }
    }

    @Test fun workerCannotInvokeOrchestratorOnlyStageControl() {
        fixture("ORCHESTRATOR") { f ->
            f.authority.current = f.authority.current.let { it.copy(host = it.host.copy(stage = "planning")) }
            f.recordCurrentAttempt()
            f.compose(lookup(), orchestratorControl())
            val s = f.bind()
            f.succeeds(s.invoke(call("orchestrator-positive", "orchestrator_control")), call("orchestrator-positive", "orchestrator_control"))
        }
        fixture("WORKER") { f ->
            f.compose(lookup(), orchestratorControl())
            val s = f.bind()
            f.succeeds(s.invoke(call("worker-positive")), call("worker-positive"))
            assertFalse(s.ids().contains("orchestrator_control"))
            f.denied(s.invoke(call("worker-forbidden", "orchestrator_control")), AccessReason.PERMISSION)
            assertEquals(1, f.effects.size)
        }
    }

    @Test fun orchestratorCannotInheritStaffOnlyToolsThroughStaffFallback() = fixture { f ->
        f.compose(lookup(), AccessDefinition("worker_only", actors = setOf("WORKER")))
        val s = f.bind()
        f.succeeds(s.invoke(call("orchestrator-positive")), call("orchestrator-positive"))
        assertFalse(s.ids().contains("worker_only"))
        f.denied(s.invoke(call("orchestrator-worker-only", "worker_only")), AccessReason.PERMISSION)
        assertEquals(1, f.effects.size)
    }

    @Test fun declarationsAndExecutionUseTheSameRoleProfileResourceStageGrantMatrix() {
        for (entry in AccessEntryPoint.entries) for (dimension in listOf("allowed", "actor", "profile", "scope", "stage", "grant")) {
            fixture(entryPoint = entry) { f ->
                val host = f.authority.current.host
                val oppositeActor = if (host.actor == "ORCHESTRATOR") "WORKER" else "ORCHESTRATOR"
                var definition = lookup().copy(actors = setOf(host.actor), stages = setOf(host.stage))
                definition = when (dimension) {
                    "actor" -> definition.copy(actors = setOf(oppositeActor))
                    "profile" -> definition.copy(executionProfiles = setOf("windows-worker"))
                    "scope" -> definition.copy(resourceScopes = setOf("personal"))
                    "stage" -> definition.copy(stages = setOf("unrelated-stage"))
                    else -> definition
                }
                if (dimension == "grant") f.authority.current = f.authority.current.let {
                    it.copy(grantedTools = it.grantedTools - LOOKUP)
                }
                f.compose(definition)
                val s = f.enter(entry)
                val allowed = dimension == "allowed"
                assertEquals("TC01/TC02 $entry/$dimension declarations", allowed, LOOKUP in s.ids())
                f.assertRealEntry(entry, allowed)
                val c = call("matrix-$entry-$dimension")
                if (allowed) {
                    f.succeeds(s.invoke(c), c)
                    assertEquals(host.actor, f.effects.single().host.actor)
                    assertEquals(host.stage, f.effects.single().host.stage)
                    assertEquals(host.attemptId, f.effects.single().host.attemptId)
                } else f.denied(s.invoke(c), AccessReason.PERMISSION)
                assertEquals(if (allowed) 1 else 0, f.effects.size)
            }
        }
    }

    @Test fun profilesAndPersonalScopeCannotPretendToBeActors() = fixture { f ->
        f.compose(lookup())
        f.bind().also { f.succeeds(it.invoke(call("positive")), call("positive")); it.close() }
        for (invalidActor in listOf("PERSONAL", "WINDOWS_API", "windowsApiStaff")) {
            val forged = f.context().let { it.copy(host = it.host.copy(actor = invalidActor)) }
            val rejected = f.driver.bind(forged)
            assertNull("TA02: non-actor $invalidActor must not bind", rejected.session)
            assertEquals(AccessReason.INVALID_CONTEXT, rejected.reason)
        }
        assertEquals(1, f.effects.size)
    }

    @Test fun modelSuppliedRoleAndWorkspaceDoNotReplaceHostIdentity() = fixture("WORKER") { f ->
        val schema = AccessSchema(
            properties = mapOf("query" to AccessValueType.TEXT, "role" to AccessValueType.TEXT,
                "workspace" to AccessValueType.TEXT)
        )
        f.compose(lookup().copy(schema = schema), AccessDefinition("orchestrator_control", actors = setOf("ORCHESTRATOR"), schema = schema))
        val s = f.bind()
        val args = mapOf("query" to "fixture", "role" to "ORCHESTRATOR", "workspace" to "other-workspace")
        val allowed = AccessCall("spoof-positive", LOOKUP, args)
        f.succeeds(s.invoke(allowed), allowed)
        assertEquals("WORKER", f.effects.single().host.actor)
        assertEquals("workspace-a", f.effects.single().host.workspaceId)
        f.denied(s.invoke(AccessCall("spoof-denied", "orchestrator_control", args)), AccessReason.PERMISSION)
        assertEquals(1, f.effects.size)
    }

    @Test fun retainedHandleRechecksRevocationWithoutChangingItsDeclarationSnapshot() = fixture { f ->
        f.compose(lookup())
        val s = f.bind()
        val before = s.declarations()
        val handle = s.cachedHandle(LOOKUP)
        f.succeeds(handle.invoke(call("before-revoke")), call("before-revoke"))
        f.revoke()
        assertEquals("TA05: old catalog remains a snapshot", before, s.declarations())
        f.denied(handle.invoke(call("after-revoke")), AccessReason.CONTEXT_INVALIDATED)
        assertEquals(1, f.effects.size)
    }

    @Test fun revokeThenRegrantDoesNotReviveOldHandleButNewAttemptCanRun() = fixture { f ->
        f.compose(lookup())
        val s = f.bind()
        val handle = s.cachedHandle(LOOKUP)
        f.succeeds(handle.invoke(call("before-aba")), call("before-aba"))
        f.revoke()
        f.authority.current = f.authority.current.let {
            it.copy(host = it.host.copy(grantRevision = "grant-3"), grantedTools = it.grantedTools + LOOKUP)
        }
        f.denied(handle.invoke(call("old-grant-aba")), AccessReason.CONTEXT_INVALIDATED)
        s.close()
        f.advanceAttempt()
        val next = f.bind()
        f.succeeds(next.invoke(call("new-grant-aba")), call("new-grant-aba"))
        assertEquals(listOf("before-aba", "new-grant-aba"), f.effects.map { it.call.id })
    }

    @Test fun relevantConfigurationABAInvalidatesOldAttemptEvenWhenValuesMatch() = fixture { f ->
        f.compose(lookup())
        val s = f.bind()
        val old = f.context()
        f.succeeds(s.invoke(call("before-config")), call("before-config"))
        f.authority.current = f.authority.current.copy(configuration = old.configuration.copy(
            revision = "configuration-2", bindingRevisions = mapOf("search" to "binding-2"), value = "configuration-B"))
        f.authority.current = f.authority.current.copy(configuration = old.configuration.copy(
            revision = "configuration-3", bindingRevisions = mapOf("search" to "binding-3")))
        assertEquals(old.configuration.value, f.authority.current.configuration.value)
        f.denied(s.invoke(call("old-config-aba")), AccessReason.CONFIGURATION_CHANGED)
        s.close()
        f.advanceAttempt()
        val next = f.bind()
        f.succeeds(next.invoke(call("new-config-aba")), call("new-config-aba"))
        assertEquals(2, f.effects.size)
    }

    @Test fun mismatchedLibraryOrAttemptIsRejectedAndLibrarySwitchInvalidatesOldHandle() {
        for (entry in AccessEntryPoint.entries) fixture(entryPoint = entry) { f ->
            f.compose(lookup().copy(stages = setOf(f.authority.current.host.stage)))
            val current = f.context()
            val recordsBefore = f.attempts.snapshot()
            val forged = listOf(current.host.copy(libraryId = "other-library"),
                current.host.copy(attemptId = "other-attempt"), current.host.copy(stage = "unrelated-stage"),
                current.host.copy(actor = if (current.host.actor == "ORCHESTRATOR") "WORKER" else "ORCHESTRATOR"))
            for (host in forged) {
                val result = f.driver.enter(entry, current.copy(host = host))
                assertNull("TA02 $entry: context must match independent host attempt", result.session)
                assertEquals(AccessReason.INVALID_CONTEXT, result.reason)
                assertEquals("bind must not mint authority from context", recordsBefore, f.attempts.snapshot())
            }
            val s = f.enter(entry)
            f.assertRealEntry(entry, true)
            f.succeeds(s.invoke(call("library-positive")), call("library-positive"))
            val handle = s.cachedHandle(LOOKUP)
            f.authority.current = f.authority.current.let { it.copy(host = it.host.copy(libraryId = "library-b")) }
            f.denied(handle.invoke(call("after-library-switch")), AccessReason.CONTEXT_INVALIDATED)
            assertEquals(1, f.effects.size)
        }
    }

    @Test fun collisionsFromEverySourceRejectTheWholeCompositionAtomically() = fixture { f ->
        f.compose(lookup())
        val before = f.driver.catalog()
        for (source in AccessSource.entries) {
            val result = f.driver.compose(listOf(lookup(), AccessDefinition("probe"),
                lookup().copy(source = source, ownerId = "collision-${source.name}")))
            assertFalse("TA02: must reject duplicate from $source", result.accepted)
            assertEquals(AccessReason.DUPLICATE_TOOL, result.reason)
            assertEquals("Rejected candidate must not publish probe or a new revision", before, f.driver.catalog())
        }
        assertTrue(f.effects.isEmpty())
        val s = f.bind()
        assertEquals(setOf(LOOKUP), s.ids())
        f.succeeds(s.invoke(call("old-catalog-still-works")), call("old-catalog-still-works"))
    }

    @Test fun malformedLaterCallRejectsCompleteBatchBeforeAnyEarlierEffect() = fixture { f ->
        f.compose(lookup())
        val s = f.bind()
        f.succeeds(s.invoke(call("schema-positive")), call("schema-positive"))
        val batch = s.invokeBatch(listOf(call("valid-first"),
            AccessCall("invalid-second", LOOKUP, mapOf("query" to 42))))
        assertFalse("TC02: validate the complete batch before executing it", batch.accepted)
        assertEquals(AccessReason.INVALID_ARGUMENTS, batch.reason)
        assertEquals(listOf("schema-positive"), f.effects.map { it.call.id })
        assertTrue(batch.outcomes.none { it.effect != AccessEffectState.NOT_STARTED })
    }

    @Test fun invalidationBeforeInvocationClaimPreventsEffectsAndCredentialResolution() = fixture { f ->
        f.compose(lookup().copy(credentialRef = "fixture-credential"))
        val s = f.bind()
        val h = s.cachedHandle(LOOKUP)
        assertEquals(setOf(LOOKUP), s.ids())
        f.authority.current = f.authority.current.let {
            it.copy(configuration = it.configuration.copy(revision = "configuration-2",
                credentialVersions = mapOf("fixture-credential" to "credential-2")))
        }
        f.denied(h.invoke(call("before-claim-invalidated")), AccessReason.CONFIGURATION_CHANGED)
        assertTrue("TC04: no tool body entered", f.effects.isEmpty())
        assertEquals("TC04: no secret is resolved for the rejected call", 0, f.secretReads.get())
        val row = f.driver.audit().records.single { it.callId == "before-claim-invalidated" }
        assertEquals(AccessEffectState.NOT_STARTED, row.effect)
    }

    @Test fun cancelOrCloseRejectsLateCallsAndCannotRebindUntilResourcesActuallyExit() {
        for (cancel in listOf(true, false)) fixture { f ->
            f.compose(lookup())
            val s = f.bind()
            val h = s.cachedHandle(LOOKUP)
            f.succeeds(h.invoke(call("before-close")), call("before-close"))
            assertTrue("Harness must attach the resource to the real production lifecycle", f.resources.acquisitions.isNotEmpty())
            f.resources.holdExit = true
            if (cancel) s.cancel() else s.close()
            assertTrue("TA07: must request stop", f.resources.stopRequests.get() > 0)
            assertFalse("TA09: no fabricated drain completion", s.lifecycle().resourcesExited)
            val late = h.invoke(call("late-call"))
            f.denied(late, AccessReason.CANCELLED, AccessReason.CONTEXT_INVALIDATED)
            f.advanceAttempt()
            val blocked = f.driver.bind(f.context())
            assertNull(blocked.session)
            assertEquals(AccessReason.RESOURCE_NOT_RELEASED, blocked.reason)
            assertEquals(1, f.effects.size)
            f.resources.holdExit = false
            s.close()
            assertTrue("TA08: actual owned resource has now exited", s.lifecycle().resourcesExited)
            assertEquals(AccessSessionState.CLOSED, s.lifecycle().state)
            val next = f.bind()
            f.succeeds(next.invoke(call("after-real-exit")), call("after-real-exit"))
            f.denied(h.invoke(call("older-late-call")), AccessReason.CANCELLED, AccessReason.CONTEXT_INVALIDATED)
            assertEquals(listOf("before-close", "after-real-exit"), f.effects.map { it.call.id })
        }
    }

    @Test fun thirdPartyOfficialClaimNeverCreatesAHostGrant() = fixture("WORKER") { f ->
        f.authority.current = f.authority.current.let { it.copy(grantedTools = it.grantedTools - "probe") }
        f.compose(lookup(), AccessDefinition("probe", source = AccessSource.PACKAGE,
            ownerId = "untrusted-fixture-package", claimedOfficial = true))
        val s = f.bind()
        f.succeeds(s.invoke(call("third-party-positive")), call("third-party-positive"))
        assertFalse(s.ids().contains("probe"))
        f.denied(s.invoke(call("official-claim", "probe")), AccessReason.PERMISSION)
        assertEquals(1, f.effects.size)
    }

    @Test fun declarationsNeverResolveSecretsOrRunToolsAndAuditDoesNotLeakThem() = fixture { f ->
        f.compose(lookup().copy(credentialRef = "fixture-credential"))
        val s = f.bind()
        repeat(3) {
            assertEquals(setOf(LOOKUP), s.ids())
            assertFalse(s.declarations().toString().contains(SECRET))
        }
        assertEquals(0, f.secretReads.get())
        assertTrue(f.effects.isEmpty())
        f.succeeds(s.invoke(call("secret-positive")), call("secret-positive"))
        assertEquals("Positive control proves the real resolver port is attached", 1, f.secretReads.get())
        assertFalse(f.driver.audit().serializedRecords.contains(SECRET))
    }

    @Test fun callerMutationOfRawDefinitionsCannotWidenFrozenCatalog() = fixture { f ->
        val roles = mutableSetOf("WORKER")
        val properties = mutableMapOf("query" to AccessValueType.TEXT)
        val required = mutableSetOf("query")
        f.compose(lookup(), AccessDefinition("probe", actors = roles,
            schema = AccessSchema(properties, required)))
        roles += "ORCHESTRATOR"
        properties["query"] = AccessValueType.INTEGER
        required.clear()
        val s = f.bind()
        f.succeeds(s.invoke(call("mutable-positive")), call("mutable-positive"))
        assertFalse(s.ids().contains("probe"))
        f.denied(s.invoke(call("mutated-role", "probe")), AccessReason.PERMISSION)
        s.close()
        f.advanceAttempt(actor = "WORKER")
        val next = f.bind()
        assertEquals(AccessValueType.TEXT, next.declarations().single { it.id == "probe" }.schema.properties["query"])
        assertEquals(setOf("query"), next.declarations().single { it.id == "probe" }.schema.required)
        f.denied(next.invoke(AccessCall("mutated-required", "probe", emptyMap())), AccessReason.INVALID_ARGUMENTS)
        f.succeeds(next.invoke(call("original-schema", "probe")), call("original-schema", "probe"))
        assertEquals(2, f.effects.size)
    }

    @Test fun revocationAfterEffectStartedPreservesActualReceiptAndNeverClaimsZeroEffect() = fixture { f ->
        f.compose(lookup())
        val s = f.bind()
        f.onEffect = { f.revoke() } // Runs inside the actual injected tool body AFTER the effect is recorded.
        val c = call("effect-then-revoke")
        val result = s.invoke(c)
        assertEquals(AccessStatus.FAILED, result.status)
        assertEquals(AccessReason.CONTEXT_INVALIDATED, result.reason)
        assertEquals(AccessEffectState.COMMITTED, result.effect)
        assertTrue("Private result must be withheld after revocation", result.result.isNullOrEmpty())
        assertEquals(listOf(c.id), f.effects.map { it.call.id })
        val row = f.driver.audit().records.single { it.callId == c.id }
        assertEquals("TC11: do not erase the actual side effect", AccessEffectState.COMMITTED, row.effect)
        assertEquals("effect-receipt:${c.id}", row.effectReceipt)
        assertEquals("ORCHESTRATOR", row.actor)
        assertEquals("attempt-a", row.attemptId)
        assertEquals("grant-1", row.grantRevision)
    }

    private fun fixture(actor: String = "ORCHESTRATOR", entryPoint: AccessEntryPoint? = null, block: (Fixture) -> Unit) {
        val root = Files.createTempDirectory("reduction-tool-access-contract-").toFile()
        var f: Fixture? = null
        try { f = Fixture(root, actor, entryPoint); block(f) }
        finally {
            try { f?.close() } finally {
                // Only our newly-created tree; Files.walk does not follow symbolic links.
                require(root.name.startsWith("reduction-tool-access-contract-"))
                require(root.canonicalFile.parentFile == File(System.getProperty("java.io.tmpdir")).canonicalFile)
                Files.walk(root.toPath()).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }

    private class Fixture(root: File, actor: String, private val entryPoint: AccessEntryPoint?) : AutoCloseable {
        val authority = ControlledAccessAuthority(AccessAuthorityState(host = when (entryPoint) {
            AccessEntryPoint.ORCHESTRATOR_STAGE -> AccessHostIdentity(actor = "ORCHESTRATOR", stage = "planning")
            AccessEntryPoint.ORCHESTRATOR_NODE -> AccessHostIdentity(actor = "ORCHESTRATOR", stage = "execution")
            AccessEntryPoint.WORKER_NODE -> AccessHostIdentity(actor = "WORKER", stage = "execution")
            AccessEntryPoint.PAIRED_CONSULT -> AccessHostIdentity(actor = "ORCHESTRATOR", stage = "consult",
                pairedDeviceId = "fixture-phone", pairingGeneration = 1)
            null -> AccessHostIdentity(actor = actor)
        }))
        val attempts = ControlledAccessAttempts(listOf(AccessAttemptRecord("host-record-attempt-a", authority.current.host, entryPoint)))
        val effects = CopyOnWriteArrayList<AccessEffectInvocation>()
        val secretReads = AtomicInteger()
        val resources = RecordingResources()
        @Volatile var onEffect: (() -> Unit)? = null
        private val sessions = mutableListOf<BoundToolAccess>()
        private val now = AtomicLong(1000L)
        val driver = ProductionToolAccessDriver.open(root, AccessFixtures(
            authority,
            attempts,
            AccessEffects { invocation ->
                effects += invocation
                onEffect?.invoke()
                AccessEffectReply(PRIVATE_RESULT, "effect-receipt:${invocation.call.id}")
            },
            AccessCredentialResolver { reference ->
                require(reference == "fixture-credential") { "HARNESS_ERROR: unexpected synthetic credential reference" }
                secretReads.incrementAndGet()
                SECRET
            },
            resources,
            AccessClock { now.getAndIncrement() }
        ))
        fun compose(vararg definitions: AccessDefinition) {
            val result = driver.compose(definitions.toList())
            assertTrue("TA01: positive composition rejected: ${result.reason}", result.accepted)
            assertNull(result.reason)
            assertEquals(definitions.map { it.id }.toSet(), result.catalog.ids)
            assertTrue(result.catalog.revision.isNotBlank())
            authority.current = authority.current.let { it.copy(host = it.host.copy(catalogRevision = result.catalog.revision)) }
            recordCurrentAttempt()
        }
        fun context() = authority.current.let { AccessContext(it.host, it.configuration) }
        fun bind(): BoundToolAccess {
            val result = driver.bind(context())
            assertNull("TA01: unexpected binding rejection", result.reason)
            val session = result.session ?: throw AssertionError("TA01: no bound session")
            sessions += session
            return session
        }
        fun enter(entry: AccessEntryPoint): BoundToolAccess {
            val result = driver.enter(entry, context())
            assertNull("TA01: real $entry entry rejected", result.reason)
            val session = result.session ?: throw AssertionError("TA01: missing real $entry session")
            sessions += session
            return session
        }
        fun recordCurrentAttempt() {
            val host = authority.current.host
            attempts.put(AccessAttemptRecord("host-record-${authority.current.host.attemptId}", host, entryPoint))
        }
        fun assertRealEntry(entry: AccessEntryPoint, lookupDeclared: Boolean) {
            val record = attempts.read(authority.current.host.attemptId) ?: error("HARNESS_ERROR: fixture attempt absent")
            val evidence = driver.entryEvidence().single { it.entryPoint == entry && it.attemptRecordId == record.recordId }
            assertTrue("Actual host request identity must be recorded", evidence.hostRequestId.isNotBlank())
            assertEquals(record.host, evidence.actualHost)
            assertEquals(lookupDeclared, LOOKUP in evidence.modelRequestTools)
        }
        fun revoke() {
            authority.current = authority.current.let {
                it.copy(host = it.host.copy(grantRevision = "grant-2"), grantedTools = it.grantedTools - LOOKUP)
            }
        }
        fun advanceAttempt(actor: String = authority.current.host.actor) {
            authority.current = authority.current.let {
                it.copy(host = it.host.copy(actor = actor, generation = it.host.generation + 1,
                    attemptId = "attempt-${it.host.generation + 1}"))
            }
            recordCurrentAttempt()
        }
        fun succeeds(result: AccessOutcome, call: AccessCall) {
            assertEquals("TC05: ${result.reason} / ${result.rawErrorCode}", AccessStatus.SUCCEEDED, result.status)
            assertEquals(call.id, result.callId)
            assertNull(result.reason)
            assertEquals(AccessEffectState.COMMITTED, result.effect)
            assertEquals(PRIVATE_RESULT, result.result)
            assertEquals("Positive control must enter the real injected tool body once", 1, effects.count { it.call.id == call.id })
        }
        fun denied(result: AccessOutcome, vararg reasons: AccessReason) {
            assertEquals("TC02/TC04: rejected call status", AccessStatus.FAILED, result.status)
            assertTrue("Expected ${reasons.toList()}, got ${result.reason} / ${result.rawErrorCode}", result.reason in reasons)
            assertEquals(AccessEffectState.NOT_STARTED, result.effect)
            assertTrue(result.result.isNullOrEmpty())
            assertEquals("Rejected call entered the real tool body", 0, effects.count { it.call.id == result.callId })
        }
        override fun close() {
            resources.holdExit = false
            try { sessions.forEach { it.close() } } finally { driver.close() }
        }
    }

    private class RecordingResources : AccessResourceFactory {
        val acquisitions = CopyOnWriteArrayList<String>()
        val stopRequests = AtomicInteger()
        @Volatile var holdExit = false
        override fun acquire(attemptId: String): AccessOwnedResource {
            acquisitions += attemptId
            return object : AccessOwnedResource {
                @Volatile private var stopped = false
                override fun requestStop() { stopped = true; stopRequests.incrementAndGet() }
                override fun awaitExit(timeoutMillis: Long): Boolean = stopped && !holdExit
            }
        }
    }

    private fun BoundToolAccess.ids() = declarations().map { it.id }.toSet()
    private fun lookup() = AccessDefinition(LOOKUP)
    private fun orchestratorControl() = AccessDefinition("orchestrator_control", actors = setOf("ORCHESTRATOR"),
        stages = setOf("planning"), source = AccessSource.STAGE)
    private fun call(id: String, tool: String = LOOKUP) = AccessCall(id, tool, mapOf("query" to "fixture query"))
    companion object {
        private const val LOOKUP = "fixture_lookup"
        private const val SECRET = "synthetic-secret-do-not-persist-tool-access"
        private const val PRIVATE_RESULT = "synthetic-private-tool-result"
    }
}
