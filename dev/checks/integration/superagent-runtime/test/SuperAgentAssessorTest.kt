package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentImageMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentPart
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentThreadContext
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EvalRead
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.MasterAssessor
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.MasterAssessorHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.candidateCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.parseAssessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.relatedTickets
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineOptions
import com.mindtravel.reduction.plugin.harness.superagent.core.GateResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.core.Executor as WorkerExecutor
import com.mindtravel.reduction.plugin.harness.superagent.core.Outbox as OutboxPort
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AdmissionDirection
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Assessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.array
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real SQLite, Engine, Effects and MasterAssessor; only external Source/model I/O is controlled. */
class SuperAgentAssessorTest {
    @get:Rule val directory = TemporaryFolder()
    private fun fixture(file: File = File(directory.root, "state.sqlite3")) = Fixture(file)

    @Test fun candidateDeadlineStartsOnlyAfterConfirmedSessionDelivery() = fixture().use { h ->
        val delivery = h.hold<Unit>(); val entered = CountDownLatch(1)
        h.deliver = { _, _ -> entered.countDown(); delivery }
        h.receive(); val eval = h.engine.candidate("one")!!.evalId
        h.effects.start(); assertTrue(entered.await(3, TimeUnit.SECONDS))
        assertNull(h.store.threads.get("reference:main")!!.evaluating!!.delivered)
        h.tick(10); delivery.complete(Unit); waitFor(h.effects.idle())
        val actual = h.store.threads.get("reference:main")!!.evaluating!!
        assertEquals(h.time(), actual.delivered)
        assertEquals(instantTime(h.clock.plusSeconds(60)), actual.deadline)
        assertEquals("candidate:$eval", h.delivered.single().first)
        assertEquals("candidate", JSONObject(h.delivered.single().second).getString("kind"))
    }
    @Test fun pauseLeavesTheDurableAssessmentWaitingAndUnpauseDelivers() = fixture().use { h ->
        h.paused = true; h.receive(); h.effects.start(); waitFor(h.effects.idle())
        assertTrue(h.delivered.isEmpty()); assertTrue(h.effects.pending(EffectKind.assessment))
        h.paused = false; waitFor(h.effects.idle())
        assertEquals(1, h.delivered.size); assertFalse(h.effects.pending(EffectKind.assessment))
    }
    @Test fun aQueuedStaleEvalIsDiscardedBeforeBuildingTheCandidateCard() = fixture().use { h ->
        h.receive(); h.engine.decide("one", Outcome.Ignore(AssessmentReason.Words("No work")))
        h.effects.start(); waitFor(h.effects.idle())
        assertTrue(h.delivered.isEmpty()); assertEquals(0, h.cards.get())
        assertFalse(h.effects.pending(EffectKind.assessment))
    }
    @Test fun queuedCandidatesSurviveStoreAndAssessorRestart() {
        val file = File(directory.root, "restart.sqlite3")
        lateinit var eval: String
        fixture(file).use { h -> h.receive(); eval = h.engine.candidate("one")!!.evalId; assertTrue(h.effects.pending(EffectKind.assessment, eval)) }
        fixture(file).use { h ->
            h.effects.start(); waitFor(h.effects.idle())
            assertEquals("candidate:$eval", h.delivered.single().first)
            assertNotNull(h.store.threads.get("reference:main")!!.evaluating!!.delivered)
        }
    }
    @Test fun failedDeliveryKeepsTheEvalUndeliveredUntilSuccessfulRetry() = fixture().use { h ->
        var attempts = 0
        h.deliver = { _, _ -> attempts++; if (attempts == 1) failed(IllegalStateException("offline")) else complete(Unit) }
        h.receive(); h.effects.start(); waitFor(h.effects.idle())
        assertNull(h.store.threads.get("reference:main")!!.evaluating!!.delivered)
        assertTrue(h.effects.pending(EffectKind.assessment))
        h.tick(3); waitFor(h.effects.idle())
        assertEquals(2, attempts); assertNotNull(h.store.threads.get("reference:main")!!.evaluating!!.delivered)
    }
    @Test fun explicitRequestsUseRoutingInsteadOfTheThreeEvalTools() = fixture().use { h ->
        h.strength = "explicit"; h.receive()
        rejects("orchestrator_route") { waitFor(h.assessor.context("one")) }
        rejects("orchestrator_route") { waitFor(h.assessor.read(Any(), EvalRead("one", "message"), CancelSignal())) }
        rejects("orchestrator_route") { waitFor(h.assessor.decide("one", ignoreAssessment(), CancelSignal())) }
    }
    @Test fun absentSourceContextStillAllowsReadingTheOriginalTriggerText() = fixture().use { h ->
        h.source = null; h.receive(text = "Source text")
        val result = waitFor(h.assessor.context("one"))
        assertTrue(result.getJSONObject("thread").getString("error").contains("gives no Thread context"))
        val body = waitFor(h.assessor.read(Any(), EvalRead("one", "message"), CancelSignal())) as JSONObject
        assertEquals("Source text", body.getString("text"))
        rejects("gives no Thread context") { waitFor(h.assessor.read(Any(), EvalRead("one", "thread"), CancelSignal())) }
    }
    @Test fun decisionsAndFinalTimeoutReleaseAllRetainedContext() = fixture().use { h ->
        h.receive(); waitFor(h.assessor.context("one"))
        assertEquals(1, h.assessor.retainedEvaluations())
        waitFor(h.assessor.read(Any(), EvalRead("one", "file", path = "source.txt"), CancelSignal()))
        h.engine.decide("one", Outcome.Ignore(AssessmentReason.Words("Ignore")))
        assertEquals(0, h.assessor.retainedEvaluations())
        h.receive("next", "other"); waitFor(h.assessor.context("next"))
        val thread = h.store.threads.get("reference:other")!!
        thread.expired = 2; thread.evaluating!!.delivered = "2000-01-01T00:00:00.000Z"; thread.evaluating!!.deadline = "2000-01-01T00:00:00.000Z"
        h.store.threads.save(thread); h.engine.evaluateDue()
        assertEquals(0, h.assessor.retainedEvaluations())
        assertEquals("unavailable", h.store.decisions.byThread("reference:other").single().kind)
    }
    @Test fun lateContextLoadsCannotRepopulateADecidedEvaluation() = fixture().use { h ->
        val pending = h.hold<AssessmentPart>(); val entered = CountDownLatch(1)
        h.source = Source { _, _, _ -> entered.countDown(); pending }
        h.receive(); val read = h.assessor.context("one")
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        h.engine.decide("one", Outcome.Ignore(AssessmentReason.Words("Ignore")))
        pending.complete(part("m0"))
        rejects("This assessment has finished") { waitFor(read) }
        assertEquals(0, h.assessor.retainedEvaluations())
    }
    @Test fun concurrentContextRequestsShareOneInitialLoad() = fixture().use { h ->
        val pending = h.hold<AssessmentPart>(); val calls = AtomicInteger(); val entered = CountDownLatch(1)
        h.source = Source { _, _, _ -> calls.incrementAndGet(); entered.countDown(); pending }
        h.receive(); val first = h.assessor.context("one"); assertTrue(entered.await(3, TimeUnit.SECONDS))
        val second = h.assessor.context("one"); pending.complete(part("m0"))
        waitFor(first); waitFor(second); assertEquals(1, calls.get())
    }
    @Test fun imageExtractionFailureDuringSeedingKeepsTheLoadedContextAndEarlierCachedText() = fixture().use { h ->
        val reads = AtomicInteger(); val failures = AtomicInteger()
        val messages = listOf(AssessmentMessage("m1", "actor", h.time(), "broken-image-index"),
            AssessmentMessage("m2", "actor", h.time(), "later-message"))
        val source = Source { _, _, _ -> reads.incrementAndGet(); complete(AssessmentPart(messages, JSONObject())) }
        source.imageKeys = { text ->
            if (text == "broken-image-index" && failures.getAndIncrement() == 0) error("Image index unavailable")
            emptyList()
        }
        h.source = source; h.receive()
        val context = waitFor(h.assessor.context("one"))
        assertTrue(context.getJSONObject("thread").getBoolean("complete"))
        assertEquals(2, context.getJSONObject("thread").getInt("loaded_messages"))
        val cached = waitFor(h.assessor.read(Any(), EvalRead("one", "message", messageId = "m1"), CancelSignal())) as JSONObject
        assertEquals("broken-image-index", cached.getString("text"))
        // Upstream preserves writes before the extraction failure, but does not continue that cache loop.
        rejects("Unknown message reference") { waitFor(h.assessor.read(Any(), EvalRead("one", "message", messageId = "m2"), CancelSignal())) }
        waitFor(h.assessor.context("one")); assertEquals(1, reads.get())
        h.engine.decide("one", Outcome.Ignore(AssessmentReason.Words("Ignore")))
        assertEquals(0, h.assessor.retainedEvaluations())
    }
    @Test fun callerCancellationTakesPrecedenceOverImageExtractionFailure() = fixture().use { h ->
        val caller = CancelSignal()
        val source = Source { _, _, _ -> complete(AssessmentPart(
            listOf(AssessmentMessage("m1", "actor", h.time(), "cancel-during-extraction")), JSONObject())) }
        source.imageKeys = { text ->
            if (text == "cancel-during-extraction") { caller.cancel(); error("Image index unavailable") }
            emptyList()
        }
        h.source = source; h.receive()
        try { waitFor(h.assessor.context("one", caller)); fail("Caller cancellation must reject") }
        catch (error: Throwable) { assertTrue("Expected cancellation, got ${unwrap(error)}", unwrap(error) is CancellationException) }
    }
    @Test fun contextUsesOpeningAndNeighbourWindowsWithoutDuplicatingTriggerText() = fixture().use { h ->
        val messages = (0 until 30).map { index -> AssessmentMessage("m$index", "actor", h.time(), "message $index " + "x".repeat(if (index % 4 == 0) 1800 else 80)) }
        h.source = Source("m15") { _, _, _ -> complete(AssessmentPart(messages, JSONObject())) }
        h.receive(text = messages[15].text)
        val result = waitFor(h.assessor.context("one"))
        assertFalse(result.has("instructions")); assertEquals(messages[15].text, result.getString("text"))
        val actual = result.getJSONObject("thread").getJSONArray("messages").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }.associateBy { it.getString("id") }
        }
        assertFalse(actual.getValue("m15").has("text")); assertTrue(actual.getValue("m15").getBoolean("trigger"))
        assertEquals(messages[16].text.take(1200) + "…", actual.getValue("m16").getString("text"))
        assertEquals(messages[12].text.take(400) + "…", actual.getValue("m12").getString("text"))
        assertEquals(messages[8].text.take(50), actual.getValue("m8").getString("preview"))
        val full = waitFor(h.assessor.read(Any(), EvalRead("one", "message", messageId = "m8"), CancelSignal())) as JSONObject
        assertEquals(messages[8].text, full.getString("text"))
    }
    @Test fun pageLimitAndServerReturnedCursorPermitOnlyKnownContinuation() = fixture().use { h ->
        h.pages = 2
        h.source = Source { _, cursor, _ ->
            val number = cursor?.toInt() ?: 0
            complete(AssessmentPart(listOf(AssessmentMessage("m$number", "actor", h.time(), "Page $number")), JSONObject().put("page", number), (number + 1).toString()))
        }
        h.engine.receive(h.trigger("one")); h.engine.receive(h.trigger("batch").copy(text = "x".repeat(500))); h.engine.evaluateDue()
        val result = waitFor(h.assessor.context("one"))
        assertEquals("2", result.getJSONObject("thread").getString("next_cursor"))
        assertFalse(result.getJSONObject("thread").getBoolean("complete"))
        assertEquals("trigger/batch", result.getJSONArray("batch").getJSONObject(0).getString("read"))
        rejects("Unknown thread cursor") { waitFor(h.assessor.read(Any(), EvalRead("one", "thread", cursor = "guessed"), CancelSignal())) }
        val more = waitFor(h.assessor.read(Any(), EvalRead("one", "thread", cursor = "2"), CancelSignal())) as JSONObject
        assertEquals(2, JSONObject(more.getString("text")).getInt("page"))
    }
    @Test fun repeatedPaginationCursorReportsIncompleteContext() = fixture().use { h ->
        h.pages = 4; val calls = AtomicInteger()
        h.source = Source { _, _, _ -> calls.incrementAndGet(); complete(AssessmentPart(emptyList(), JSONObject(), "same")) }
        h.receive(); val result = waitFor(h.assessor.context("one"))
        assertTrue(result.getJSONObject("thread").getString("error").contains("repeated a cursor"))
        assertEquals(2, calls.get())
    }
    @Test fun textPaginationUsesAnImmutableFirstReadSnapshotAndExactUtf16Offsets() = fixture().use { h ->
        var content = "a".repeat(3999) + "🔬" + "tail".repeat(500)
        val original = content; val reads = AtomicInteger()
        h.repository = { _, _, _ -> reads.incrementAndGet(); complete(content) }
        h.receive()
        rejects("offset 0 first") { waitFor(h.assessor.read(Any(), EvalRead("one", "file", path = "a", offset = 4000), CancelSignal())) }
        val first = waitFor(h.assessor.read(Any(), EvalRead("one", "file", path = "a"), CancelSignal())) as JSONObject
        content = "changed"
        val second = waitFor(h.assessor.read(Any(), EvalRead("one", "file", path = "a", offset = 4000), CancelSignal())) as JSONObject
        assertEquals(original, first.getString("text") + second.getString("text")); assertEquals(1, reads.get())
        assertTrue(second.isNull("next_offset"))
    }
    @Test fun imagesMustBeDiscoveredInsideTheCurrentEvaluation() = fixture().use { h ->
        val source = Source { _, _, _ -> complete(part("m0")) }
        source.imageKeys = { if (it.contains("picture")) listOf("file/key") else emptyList() }
        val seen = mutableListOf<String>()
        source.show = { _, message, key, _ -> seen.add(message.id + ":" + key); complete("attached") }
        h.source = source; h.receive(text = "picture")
        waitFor(h.assessor.context("one"))
        rejects("Unknown image reference") { waitFor(h.assessor.read(Any(), EvalRead("one", "image", imageId = "m0/guessed"), CancelSignal())) }
        rejects("not paginated") { waitFor(h.assessor.read(Any(), EvalRead("one", "image", imageId = "m0/file/key", offset = 1), CancelSignal())) }
        assertEquals("attached", waitFor(h.assessor.read(Any(), EvalRead("one", "image", imageId = "m0/file/key"), CancelSignal())))
        assertEquals(listOf("m0:file/key"), seen)
    }
    @Test fun stopCancelsAnInFlightRepositoryRead() = fixture().use { h ->
        val entered = CountDownLatch(1); val cancelled = CountDownLatch(1)
        h.repository = { _, _, signal -> signal.onCancel { cancelled.countDown() }; entered.countDown(); h.hold() }
        h.receive(); val result = h.assessor.read(Any(), EvalRead("one", "file", path = "a"), CancelSignal())
        assertTrue(entered.await(3, TimeUnit.SECONDS)); h.assessor.stop()
        assertTrue(cancelled.await(3, TimeUnit.SECONDS)); rejects("cancelled") { waitFor(result) }
    }
    @Test fun callerCancellationRejectsTheInitialReadWhileTimeoutIsReportedAsUnavailableContext() = fixture().use { h ->
        val entered = CountDownLatch(1); val cancelled = CountDownLatch(1)
        h.source = Source { _, _, signal -> signal.onCancel { cancelled.countDown() }; entered.countDown(); h.hold() }
        h.receive(); val caller = CancelSignal(); val result = h.assessor.context("one", caller)
        assertTrue(entered.await(3, TimeUnit.SECONDS)); caller.cancel(); assertTrue(cancelled.await(3, TimeUnit.SECONDS))
        try { waitFor(result); fail("Caller cancellation must reject") } catch (error: Throwable) { assertTrue(unwrap(error) is CancellationException) }
        h.timeout = 10
        val timed = waitFor(h.assessor.context("one"))
        assertFalse(timed.getJSONObject("thread").getBoolean("complete")); assertTrue(timed.getJSONObject("thread").getString("error").contains("cancelled"))
    }
    @Test fun assessmentDecisionUsesCurrentPolicyAndRecordsItsEvalIdentity() = fixture().use { h ->
        h.receive()
        val id = h.engine.candidate("one")!!.evalId
        val result = waitFor(h.assessor.decide("one", ignoreAssessment()))
        assertEquals("ignore", result.getString("state")); assertEquals(id, h.store.decisions.byThread("reference:main").single().evalId)
        rejects("No assessment") { waitFor(h.assessor.decide("one", ignoreAssessment())) }
    }
    @Test fun toolSchemasRejectUnsupportedDecisionsAndWrongReadCombinations() {
        val valid = JSONObject().put("decision", "ignore").put("rule_assessments", JSONArray())
            .put("direction", JSONObject().put("implementation_requested", false).put("target_basis", "undetermined")
                .put("requires_design_decision", false).put("evidence", "chatter"))
            .put("title", "t").put("scope", "s").put("reason", "r")
        assertEquals("ignore", parseAssessment(valid) { it }.decision)
        for (decision in listOf("reopen", "stop")) rejects("must be accept") { parseAssessment(JSONObject(valid.toString()).put("decision", decision)) { it } }
        rejects("Unknown assessment field") { parseAssessment(JSONObject(valid.toString()).put("ticket_id", "t")) { it } }
        rejects("path is required") { EvalRead.fromJson(JSONObject().put("trigger_id", "t").put("resource", "file")) }
        rejects("cursor is only") { EvalRead("t", "message", cursor = "x") }
        rejects("offset") { EvalRead.fromJson(JSONObject().put("trigger_id", "t").put("resource", "message").put("offset", 1.5)) }
    }

    private fun ignoreAssessment() = Assessment("ignore", emptyList(), AdmissionDirection(false, "undetermined", false, "chatter"), "Work", "scope", "No work")
    private class Source(override val messageId: String = "m0", val fetch: (String, String?, CancelSignal) -> CompletionStage<AssessmentPart>) : AssessmentThreadContext {
        var imageKeys: (String) -> List<String> = { emptyList() }
        var show: (Any, AssessmentImageMessage, String, CancelSignal) -> CompletionStage<Any?> = { _, _, _, _ -> failed(IllegalStateException("No images")) }
        override fun read(part: String, cursor: String?, signal: CancelSignal) = fetch(part, cursor, signal)
        override fun images(text: String) = imageKeys(text)
        override fun image(recipient: Any, message: AssessmentImageMessage, key: String, signal: CancelSignal) = show(recipient, message, key, signal)
    }
    private class Fixture(file: File) : AutoCloseable {
        val store = Store(JdbcSqliteDatabase(file))
        val control = Executors.newSingleThreadScheduledExecutor()
        var clock: Instant = Instant.parse("2026-11-30T00:00:00Z")
        val effects = Effects(store, HealthBoard(), { clock.toEpochMilli() }, control)
        @Volatile var paused = false
        var strength = "inferred"
        var timeout = 60_000L
        var pages = 10
        var source: AssessmentThreadContext? = Source { _, _, _ -> complete(part("m0")) }
        var repository: (String, Boolean, CancelSignal) -> CompletionStage<String> = { _, _, _ -> complete("File content") }
        val cards = AtomicInteger()
        val delivered = CopyOnWriteArrayList<Pair<String, String>>()
        var deliver: (String, String) -> CompletionStage<Unit> = { _, _ -> complete(Unit) }
        private val held = CopyOnWriteArrayList<CompletableFuture<*>>()
        fun <T> hold(): CompletableFuture<T> = CompletableFuture<T>().also(held::add)
        lateinit var engine: Engine
        val assessor = MasterAssessor(object : MasterAssessorHost {
            override val engine get() = this@Fixture.engine
            override val effects get() = this@Fixture.effects
            override val control get() = this@Fixture.control
            override val admissionContextTimeoutMs get() = timeout
            override val admissionContextMaxPages get() = pages
            override fun settings() = SuperAgentSettings.parse("{\"policy\":{\"rules\":[],\"sources\":{}},\"eval\":{\"mode\":\"auto\"}}")
            override fun paused() = paused
            override fun threadContext(trigger: Trigger) = source
            override fun deliver(requestId: String, text: String): CompletionStage<Unit> { delivered.add(requestId to text); return this@Fixture.deliver(requestId, text) }
            override fun candidateCard(candidate: Candidate): CompletionStage<JSONObject> { cards.incrementAndGet(); return complete(JSONObject().put("eval_id", candidate.evalId)) }
            override fun readRepository(path: String, directory: Boolean, signal: CancelSignal) = repository(path, directory, signal)
            override fun relatedTickets(tickets: List<Ticket>) = JSONObject().put("related_tickets", JSONArray()).put("tickets_total", tickets.size)
            override fun checkedImText(text: String) = text
        })
        init {
            engine = Engine(EngineOptions(store, policy = { object : Policy {
                override val version = "v1"
                override val paused = false
                override val evalTimeoutMs = 60_000L
                override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>) = GateResult(true, strength, mapOf("via" to "followup"))
                override fun revalidate(mandate: Mandate) = true
                override fun admitsInferred(rules: List<String>) = true
            } }, scope = SourceScope { _, _ -> ScopeResult(true, true) }, assessor = assessor,
                executor = object : WorkerExecutor {
                    override fun start(ticket: Ticket, assignment: Assignment) {}
                    override fun deliver(ticket: Ticket, assignment: Assignment) {}
                    override fun stop(ticket: Ticket, assignment: Assignment, reason: String) {}
                }, outbox = object : OutboxPort {
                    override fun send(message: OutboundMessage) {}
                    override fun status(id: String): String? = null
                    override fun withdraw(id: String) {}
                }, now = ::time))
        }
        fun time() = instantTime(clock)
        fun tick(seconds: Long) { clock = clock.plusSeconds(seconds) }
        fun trigger(id: String = "one", thread: String = "main", text: String = id) =
            Trigger(id, "reference", listOf(ThreadRef("reference", thread)), ActorRef("reference", "operator"), true, time(), text, emptyMap())
        fun receive(id: String = "one", thread: String = "main", text: String = id) { engine.receive(trigger(id, thread, text)); engine.evaluateDue() }
        override fun close() {
            assessor.stop(); held.forEach { it.completeExceptionally(CancellationException("fixture closed")) }
            waitFor(effects.drain()); effects.close(); control.shutdown(); check(control.awaitTermination(3, TimeUnit.SECONDS)); store.close()
        }
    }
    private companion object {
        fun part(id: String) = AssessmentPart(listOf(AssessmentMessage(id, "actor", "2026-11-30T00:00:00.000Z", "message")), JSONObject())
        fun <T> complete(value: T): CompletionStage<T> = CompletableFuture.completedFuture(value)
        fun <T> failed(error: Throwable): CompletionStage<T> = CompletableFuture<T>().also { it.completeExceptionally(error) }
        fun <T> waitFor(result: CompletionStage<T>): T = result.toCompletableFuture().get(5, TimeUnit.SECONDS)
        fun unwrap(error: Throwable): Throwable = if ((error is ExecutionException || error is CompletionException) && error.cause != null) unwrap(error.cause!!) else error
        fun rejects(message: String, action: () -> Any?) {
            try { action(); fail("Expected $message") } catch (error: Throwable) {
                val failure = unwrap(error)
                if (failure is AssertionError) throw failure
                assertTrue("Expected '$message', actual $failure", failure.message.orEmpty().contains(message))
            }
        }
    }
}
