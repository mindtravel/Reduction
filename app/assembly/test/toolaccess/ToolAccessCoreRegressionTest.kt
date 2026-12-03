package com.mindtravel.reduction.app.assembly.toolaccess

import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessAuthority
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessCall
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessConfiguration
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessContext
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessHost
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessReason
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessSession
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessStatus
import com.mindtravel.reduction.runtime.api.toolaccess.ToolActor
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAttemptRecord
import com.mindtravel.reduction.runtime.api.toolaccess.ToolBinding
import com.mindtravel.reduction.runtime.api.toolaccess.ToolClock
import com.mindtravel.reduction.runtime.api.toolaccess.ToolCredentialResolver
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectInvocation
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectReply
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectState
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffects
import com.mindtravel.reduction.runtime.api.toolaccess.ToolManifest
import com.mindtravel.reduction.runtime.api.toolaccess.ToolOwnedResource
import com.mindtravel.reduction.runtime.api.toolaccess.ToolResourceFactory
import com.mindtravel.reduction.runtime.api.toolaccess.ToolSessionState
import com.mindtravel.reduction.runtime.api.toolaccess.ToolSource
import com.mindtravel.reduction.app.assembly.tools.ToolAccessRegistry

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class ToolAccessCoreRegressionTest {
    @Test fun tc02NonJsonObjectsCannotBecomeValidArgumentsByStringification() {
        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            val effectsBefore = f.calls.size
            val values = listOf(
                object { override fun toString() = "looks like a valid query" },
                StringBuilder("looks like a valid query")
            )
            values.forEachIndexed { index, value ->
                val id = "non-json-$index"
                val result = s.invoke(call(id, mapOf("query" to value)))
                assertEquals("TC02: unsupported objects must not be converted into schema-valid strings",
                    ToolAccessReason.INVALID_ARGUMENTS, result.reason)
                assertEquals(ToolAccessStatus.FAILED, result.status)
                assertEquals(ToolEffectState.NOT_STARTED, result.effect)
                assertEquals(effectsBefore, f.calls.size)
                val audit = f.registry.audit().records.single { it.callId == id }
                assertEquals(ToolEffectState.NOT_STARTED, audit.effect)
            }
        }
    }

    @Test fun p01PublicDeclarationMutationCannotChangeLiveCapability() {
        Fixture(spec(
            mapOf("query" to field("string"), "confirm" to field("boolean")),
            setOf("query", "confirm")
        )).use { f ->
            val s = f.bind()
            assertEquals(ToolAccessReason.INVALID_ARGUMENTS, s.invoke(call("before", emptyMap())).reason)
            assertEquals(0, f.calls.size)

            val parameters = s.declarations().single().spec.toJson()
                .getJSONObject("function").getJSONObject("parameters")
            val required = parameters.getJSONArray("required")
            while (required.length() > 0) required.remove(0)
            parameters.getJSONObject("properties").put("query", field("integer"))

            assertEquals(ToolAccessReason.INVALID_ARGUMENTS, s.invoke(call("after", emptyMap())).reason)
            assertEquals(ToolAccessReason.INVALID_ARGUMENTS,
                s.invoke(call("after-type", mapOf("query" to 42, "confirm" to true))).reason)
            assertEquals(0, f.calls.size)
            val live = s.declarations().single().spec.toJson()
                .getJSONObject("function").getJSONObject("parameters")
            assertEquals("string", live.getJSONObject("properties").getJSONObject("query").getString("type"))
            assertEquals(setOf("query", "confirm"),
                (0 until live.getJSONArray("required").length()).mapTo(mutableSetOf()) { live.getJSONArray("required").getString(it) })

            positive(f, s, mapOf("query" to "valid", "confirm" to true))
        }
    }

    @Test fun p02ArgumentsMutatedAfterValidationCannotChangeTheEffectInput() {
        Fixture(credential = true).use { f ->
            val s = f.bind()
            positive(f, s)
            val arguments = linkedMapOf<String, Any?>("query" to "valid")
            f.secretHook = { arguments["query"] = 42 }
            val result = s.invoke(call("changed-arguments", arguments))
            assertEquals(ToolAccessStatus.SUCCEEDED, result.status)
            assertEquals("valid", f.calls.last().call.arguments["query"])
            assertEquals(42, arguments["query"])
        }

        Fixture(spec(
            mapOf(
                "query" to field("string"),
                "options" to JSONObject().put("type", "object").put("additionalProperties", false)
                    .put("properties", JSONObject().put("nested", field("string")))
                    .put("required", JSONArray(listOf("nested")))
            ),
            setOf("query", "options")
        ), credential = true).use { f ->
            val s = f.bind()
            positive(f, s, mapOf("query" to "valid", "options" to mapOf("nested" to "original")))
            val options = linkedMapOf<String, Any?>("nested" to "original")
            val arguments = linkedMapOf<String, Any?>("query" to "valid", "options" to options)
            f.secretHook = { options["nested"] = "changed" }
            val result = s.invoke(call("nested-arguments", arguments))
            assertEquals(ToolAccessStatus.SUCCEEDED, result.status)
            @Suppress("UNCHECKED_CAST")
            val delivered = f.calls.last().call.arguments["options"] as Map<String, Any?>
            assertEquals("original", delivered["nested"])
            assertEquals("changed", options["nested"])
        }
    }

    @Test fun p03WholeBatchDuplicatesAndSchemaFailuresProduceNoNewEffects() {
        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            val before = f.calls.size

            val duplicate = s.invokeBatch(listOf(call("duplicate"), call("duplicate")))
            assertFalse(duplicate.accepted)
            assertEquals(ToolAccessReason.INVALID_ARGUMENTS, duplicate.reason)
            assertEquals(0, f.calls.size - before)
            assertTrue(duplicate.outcomes.all { it.effect == ToolEffectState.NOT_STARTED })

            val malformed = s.invokeBatch(listOf(call("valid-first"),
                ToolAccessCall("invalid-second", "probe", mapOf("query" to 42))))
            assertFalse(malformed.accepted)
            assertEquals(ToolAccessReason.INVALID_ARGUMENTS, malformed.reason)
            assertEquals(0, f.calls.size - before)
            assertTrue(malformed.outcomes.all { it.effect == ToolEffectState.NOT_STARTED })

            val ok = s.invokeBatch(listOf(call("batch-first"), call("batch-second")))
            assertTrue(ok.accepted)
            assertEquals(2, f.calls.size - before)
        }
    }

    @Test fun p04UnknownWriteEffectIsAuditedAndSameIdCannotReexecute() {
        Fixture(effect = "external_write").use { f ->
            val s = f.bind()
            positive(f, s)
            f.execute = { throw IOException("controlled failure after external write entry") }

            val failed = s.invoke(call("effect-throws"))
            assertEquals(ToolAccessStatus.FAILED, failed.status)
            assertEquals(ToolAccessReason.EFFECT_FAILED, failed.reason)
            assertEquals(ToolEffectState.UNKNOWN, failed.effect)
            assertEquals("effect_unknown", failed.rawErrorCode)
            assertEquals(1, f.calls.count { it.call.id == "effect-throws" })
            val failedRow = f.registry.audit().records.single { it.callId == "effect-throws" }
            assertEquals(ToolAccessStatus.FAILED, failedRow.status)
            assertEquals(ToolAccessReason.EFFECT_FAILED, failedRow.reason)
            assertEquals(ToolEffectState.UNKNOWN, failedRow.effect)

            f.execute = { ToolEffectReply("must not run", "must not persist") }
            val resend = s.invoke(call("effect-throws"))
            assertEquals(ToolAccessStatus.FAILED, resend.status)
            assertEquals(ToolAccessReason.EFFECT_FAILED, resend.reason)
            assertEquals(ToolEffectState.UNKNOWN, resend.effect)
            assertEquals("effect_unknown", resend.rawErrorCode)
            assertTrue(resend.result.isNullOrEmpty())
            assertEquals("same logical call must not re-enter the write", 1,
                f.calls.count { it.call.id == "effect-throws" })
            val rows = f.registry.audit().records.filter { it.callId == "effect-throws" }
            assertEquals(2, rows.size)
            assertTrue(rows.all { it.effect == ToolEffectState.UNKNOWN })
            assertTrue(rows.none { it.effect == ToolEffectState.NOT_STARTED })
            assertTrue(rows.any { it.reason == ToolAccessReason.EFFECT_FAILED })

            val next = s.invoke(call("new-logical-call"))
            assertEquals(ToolAccessStatus.SUCCEEDED, next.status)
            assertEquals(ToolEffectState.COMMITTED, next.effect)
            assertEquals(1, f.calls.count { it.call.id == "new-logical-call" })

            val duplicate = s.invoke(call("new-logical-call"))
            assertEquals(ToolAccessStatus.FAILED, duplicate.status)
            assertEquals(ToolAccessReason.INVALID_ARGUMENTS, duplicate.reason)
            assertEquals(ToolEffectState.COMMITTED, duplicate.effect)
            assertEquals("duplicate_call", duplicate.rawErrorCode)
            assertTrue(duplicate.result.isNullOrEmpty())
            assertEquals(1, f.calls.count { it.call.id == "new-logical-call" })
        }
    }

    @Test fun p05CancellationBeforeFinalClaimPreventsSecretAndEffect() {
        Fixture(credential = true).use { f ->
            val s = f.bind()
            positive(f, s)
            val effectsBefore = f.calls.size
            val readsBefore = f.secretReads.get()
            f.grantHook = {
                f.grantHook = null
                s.cancel()
            }

            val result = s.invoke(call("cancel-at-final-grant-read"))
            assertEquals(ToolAccessStatus.FAILED, result.status)
            assertEquals(ToolAccessReason.CANCELLED, result.reason)
            assertEquals(ToolEffectState.NOT_STARTED, result.effect)
            assertEquals(effectsBefore, f.calls.size)
            assertEquals(readsBefore, f.secretReads.get())
            assertTrue(s.lifecycle().state != ToolSessionState.ACTIVE)
        }
    }

    @Test fun p06CloseIssuesStopWhileAnEffectIsBlockedWithoutHoldingTheSessionLock() {
        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            f.execute = {
                entered.countDown()
                await(release)
                ToolEffectReply("finished", "receipt")
            }
            f.stopHook = {
                stopped.countDown()
                release.countDown()
            }

            val invoking = startThread("invoke-blocked") {
                try { s.invoke(call("blocking")) } catch (t: Throwable) { failure.set(t) }
            }
            await(entered)
            val closing = startThread("close-blocked") {
                try { s.close() } catch (t: Throwable) { failure.set(t) }
            }
            try {
                assertTrue("close must issue stop while the effect is blocked",
                    stopped.await(2, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                join(invoking)
                join(closing)
            }
            failure.get()?.let { throw it }
        }
    }

    @Test fun p07CancelCloseRaceIsIdempotentAndReleasedSessionLeavesTheRegistry() {
        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            val firstStop = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stops = AtomicInteger()
            val failure = AtomicReference<Throwable?>()
            f.stopHook = {
                if (stops.incrementAndGet() == 1) {
                    firstStop.countDown()
                    await(release)
                }
            }

            val cancelling = startThread("cancel-race") {
                try { s.cancel() } catch (t: Throwable) { failure.set(t) }
            }
            try {
                await(firstStop)
                s.close()
            } finally {
                release.countDown()
                join(cancelling)
            }
            failure.get()?.let { throw it }
            assertEquals(ToolSessionState.CLOSED, s.lifecycle().state)
            assertTrue(s.lifecycle().resourcesExited)

            s.close()
            f.advance()
            val next = f.bindResult()
            assertNotNull(next.session)
            assertNull(next.reason)
        }
    }

    @Test fun p08SuccessorCannotAcquireWhileTheOldOwnerHasNotExited() {
        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            f.currentConfig = f.currentConfig.copy(revision = "configuration-b")
            val rejected = s.invoke(call("invalidated"))
            assertEquals(ToolAccessReason.CONFIGURATION_CHANGED, rejected.reason)
            assertFalse(s.lifecycle().resourcesExited)
            assertEquals(0, f.stopRequests.get())

            f.advance()
            val blocked = f.bindResult()
            assertNull(blocked.session)
            assertEquals(ToolAccessReason.RESOURCE_NOT_RELEASED, blocked.reason)
            assertEquals(1, f.acquired.get())

            s.close()
            assertTrue(s.lifecycle().resourcesExited)
            val next = f.bindResult()
            assertNotNull(next.session)
            assertEquals(2, f.acquired.get())
        }
    }

    @Test fun p09RemovedAttemptOrGrantWithholdsPrivateResultButKeepsCommittedReceipt() {
        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            f.execute = {
                f.recordPresent = false
                ToolEffectReply("private old attempt result", "actual committed receipt")
            }
            val outcome = s.invoke(call("record-removed-during-effect"))
            assertEquals(ToolAccessStatus.FAILED, outcome.status)
            assertEquals(ToolAccessReason.CONTEXT_INVALIDATED, outcome.reason)
            assertEquals(ToolEffectState.COMMITTED, outcome.effect)
            assertTrue(outcome.result.isNullOrEmpty())
            val row = f.registry.audit().records.single { it.callId == "record-removed-during-effect" }
            assertEquals(ToolEffectState.COMMITTED, row.effect)
            assertEquals("actual committed receipt", row.effectReceipt)
        }

        Fixture().use { f ->
            val s = f.bind()
            positive(f, s)
            f.execute = {
                f.grants = f.grants - "probe"
                ToolEffectReply("private revoked result", "revoked committed receipt")
            }
            val outcome = s.invoke(call("grant-removed-during-effect"))
            assertEquals(ToolAccessStatus.FAILED, outcome.status)
            assertEquals(ToolAccessReason.CONTEXT_INVALIDATED, outcome.reason)
            assertEquals(ToolEffectState.COMMITTED, outcome.effect)
            assertTrue(outcome.result.isNullOrEmpty())
            assertEquals("revoked committed receipt",
                f.registry.audit().records.single { it.callId == "grant-removed-during-effect" }.effectReceipt)
        }
    }

    @Test fun p10CredentialCanaryNeverLeaksFromResultReceiptAuditToStringOrError() {
        Fixture(credential = true).use { f ->
            val s = f.bind()
            positive(f, s)
            assertFalse(f.registry.audit().serializedRecords.contains(SECRET))

            f.execute = { ToolEffectReply("safe result", "provider echoed " + it.credentialUsed) }
            val receiptEcho = s.invoke(call("credential-echo-receipt"))
            assertEquals(ToolAccessStatus.SUCCEEDED, receiptEcho.status)
            assertEquals(ToolEffectState.COMMITTED, receiptEcho.effect)
            assertFalse(receiptEcho.result.orEmpty().contains(SECRET))
            assertFalse(f.calls.last().toString().contains(SECRET))
            assertFalse(f.registry.audit().serializedRecords.contains(SECRET))

            f.execute = { ToolEffectReply("provider echoed " + it.credentialUsed, "receipt") }
            val resultEcho = s.invoke(call("credential-echo-result"))
            assertEquals(ToolAccessStatus.SUCCEEDED, resultEcho.status)
            assertEquals(ToolEffectState.COMMITTED, resultEcho.effect)
            assertFalse(resultEcho.result.orEmpty().contains(SECRET))
            assertFalse(f.registry.audit().serializedRecords.contains(SECRET))

            f.execute = { throw IOException("failure echoed " + it.credentialUsed) }
            val errorEcho = s.invoke(call("credential-echo-error"))
            assertEquals(ToolAccessStatus.FAILED, errorEcho.status)
            assertEquals(ToolAccessReason.EFFECT_FAILED, errorEcho.reason)
            assertEquals(ToolEffectState.UNKNOWN, errorEcho.effect)
            assertFalse(errorEcho.rawErrorCode.orEmpty().contains(SECRET))
            assertFalse(f.registry.audit().serializedRecords.contains(SECRET))
        }
    }

    private class Fixture(
        private val schema: ToolSpec = spec(mapOf("query" to field("string")), setOf("query")),
        credential: Boolean = false,
        effect: String = "external_read"
    ) : AutoCloseable {
        @Volatile var currentHost = ToolAccessHost(ToolActor.ORCHESTRATOR, "windows-api", setOf("workspace"),
            "library-a", "workspace-a", "execution", "ticket-a", "node-a", "attempt-a", 1,
            "grant-a", "catalog-0")
        @Volatile var currentConfig = ToolAccessConfiguration("configuration-a")
        @Volatile var recordPresent = true
        @Volatile var grants = setOf("probe")
        var grantHook: (() -> Unit)? = null
        var secretHook: (() -> Unit)? = null
        var stopHook: (() -> Unit)? = null
        var execute: (ToolEffectInvocation) -> ToolEffectReply =
            { ToolEffectReply("safe result", "receipt:" + it.call.id) }
        val calls = CopyOnWriteArrayList<ToolEffectInvocation>()
        val stopRequests = AtomicInteger()
        val secretReads = AtomicInteger()
        val acquired = AtomicInteger()
        private val sessions = mutableListOf<ToolAccessSession>()
        val registry = ToolAccessRegistry(
            object : ToolAccessAuthority {
                override fun host() = currentHost
                override fun configuration() = currentConfig
                override fun attempt(attemptId: String) =
                    if (recordPresent && attemptId == currentHost.attemptId)
                        ToolAttemptRecord("record-a", currentHost, null) else null
                override fun grantedTools(): Set<String> {
                    grantHook?.invoke()
                    return grants
                }
            },
            ToolEffects { invocation ->
                calls += invocation
                execute(invocation)
            },
            ToolCredentialResolver {
                secretReads.incrementAndGet()
                secretHook?.invoke()
                SECRET
            },
            ToolResourceFactory {
                acquired.incrementAndGet()
                object : ToolOwnedResource {
                    override fun requestStop() {
                        stopRequests.incrementAndGet()
                        stopHook?.invoke()
                    }
                    override fun awaitExit(timeoutMillis: Long) = true
                }
            },
            ToolClock { 1000L }
        )

        init {
            val composed = registry.compose(listOf(ToolManifest(
                "probe", schema, setOf(ToolActor.ORCHESTRATOR), setOf("windows-api"), setOf("workspace"),
                setOf("execution"), ToolSource.BUILTIN, "core-regression",
                "r1", if (credential) "credential-a" else null, effect
            )))
            check(composed.accepted) { "positive composition rejected: ${composed.reason}" }
            currentHost = currentHost.copy(catalogRevision = composed.catalog.revision)
        }

        fun bindResult(): ToolBinding =
            registry.bind(ToolAccessContext(currentHost, currentConfig)).also { it.session?.let(sessions::add) }

        fun bind(): ToolAccessSession =
            requireNotNull(bindResult().session) { "positive bind rejected" }

        fun advance() {
            currentHost = currentHost.copy(attemptId = "attempt-b", generation = 2)
        }

        override fun close() {
            grantHook = null
            secretHook = null
            stopHook = null
            sessions.asReversed().forEach { it.close() }
        }
    }

    private companion object {
        private const val SECRET = "core-regression-synthetic-credential"

        private fun field(type: String) = JSONObject().put("type", type)

        private fun spec(properties: Map<String, JSONObject>, required: Set<String>): ToolSpec {
            val fields = JSONObject()
            properties.forEach { (name, value) -> fields.put(name, value) }
            val parameters = JSONObject().put("type", "object").put("properties", fields)
                .put("additionalProperties", false)
            if (required.isNotEmpty()) parameters.put("required", JSONArray(required.toList()))
            return ToolSpec.fromDeclaration(JSONObject().put("type", "function").put("function",
                JSONObject().put("name", "probe").put("description", "core regression probe")
                    .put("parameters", parameters)))
        }

        private fun call(id: String, arguments: Map<String, Any?> = mapOf("query" to "valid")) =
            ToolAccessCall(id, "probe", arguments)

        private fun positive(f: Fixture, s: ToolAccessSession,
                             arguments: Map<String, Any?> = mapOf("query" to "valid")) {
            val result = s.invoke(call("positive", arguments))
            assertEquals(ToolAccessStatus.SUCCEEDED, result.status)
            assertEquals(ToolEffectState.COMMITTED, result.effect)
            assertEquals(1, f.calls.count { it.call.id == "positive" })
        }

        private fun startThread(name: String, body: () -> Unit): Thread =
            thread(start = false, isDaemon = true, name = name) { body() }.also { it.start() }

        private fun await(latch: CountDownLatch) {
            check(latch.await(2, TimeUnit.SECONDS)) { "latch timeout" }
        }

        private fun join(t: Thread) {
            t.join(2000)
            check(!t.isAlive) { "thread did not exit: ${t.name}" }
        }
    }
}
