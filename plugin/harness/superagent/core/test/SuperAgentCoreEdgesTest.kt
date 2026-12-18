package com.mindtravel.reduction.plugin.harness.superagent.core


import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/**
 * Engine behaviors the runtime relies on: intake, acceptance, stop, pause, timeout,
 * authorization, reply routing, followed-thread closure and recovery. All transitions use Engine.
 * The external ports only record/enqueue; callbacks are explicit test actions.
 */
class SuperAgentCoreEdgesTest {
    /** Engine.receive must compare normalized instants. */
    @Test fun threadLastAtTracksTheNewestInstantAcrossCompactOffsets() {
        val h = Harness()
        val observed = listOf("early" to "2026-09-23T12:30:00+0800", "later" to "2026-09-23T05:00:00Z").map { (id, at) ->
            assertEquals("stored", h.engine.receive(h.trigger(id).copy(at = at)))
            listOf(h.repo.triggers.get(id)!!.at, h.repo.threads.get("chat:main")!!.lastAt)
        }
        assertEquals(listOf(
            listOf("2026-09-23T04:30:00.000Z", "2026-09-23T04:30:00.000Z"),
            listOf("2026-09-23T05:00:00.000Z", "2026-09-23T05:00:00.000Z")
        ), observed)
    }
    @Test fun aTriggerIsStoredOnceAndOneEvaluationPerThreadLeavesLaterArrivalsForTheNextBatch() {
        val h = Harness()
        assertEquals("stored", h.engine.receive(h.trigger("one")))
        assertEquals("duplicate", h.engine.receive(h.trigger("one")))
        assertEquals(listOf("one"), h.repo.threads.get("chat:main")!!.pending)
        h.engine.evaluateDue()
        h.tick(1); assertEquals("stored", h.engine.receive(h.trigger("two"))); h.engine.evaluateDue()
        assertEquals(1, h.requests.size)
        assertEquals(listOf("one"), h.engine.candidate("one")!!.triggers.map { it.id })
        assertEquals(listOf("two"), h.repo.threads.get("chat:main")!!.pending)
    }
    @Test fun acceptingTheSameTriggerAgainReturnsItsOneTicket() {
        val h = Harness()
        val id = h.accept()
        val first = h.repo.decisions.byThread("chat:main").single()
        val again = h.engine.decide("one", h.outcome().copy(title = "Other"))
        assertEquals(first.id, again.id)
        assertEquals(id, again.ticketId)
        h.engine.reevaluate("one"); h.engine.evaluateDue()
        assertEquals(listOf(id), h.repo.tickets.list().map { it.id })
        assertEquals("Work", h.repo.tickets.get(id)!!.title)
        assertEquals(1, h.starts.size)
    }
    @Test fun aHumanStopEndsTheTicketAndALaterMessageGoesToANewEvaluation() {
        val h = Harness()
        val id = h.accept()
        val running = h.repo.tickets.get(id)!!.assignments.single().id
        assertEquals("stopped", h.engine.stopTicket(id, "Enough").ended!!.outcome)
        assertEquals(listOf(id to running), h.stops)
        h.tick(1); h.engine.receive(h.trigger("later")); h.engine.evaluateDue()
        assertEquals("stopped", h.repo.tickets.get(id)!!.ended!!.outcome)
        assertEquals(1, h.starts.size)
        assertTrue(h.repo.triggers.disposition("later")!!.fanout.isEmpty())
        assertEquals(listOf("later"), h.engine.candidate("later")!!.triggers.map { it.id })
    }
    @Test fun undeliveredEvalNeverExpiresAndThirdDeliveredExpiryBecomesUnavailable() {
        val h = Harness()
        h.engine.receive(h.trigger("one")); h.engine.evaluateDue()
        val original = h.requests.single()
        h.tick(600); h.engine.evaluateDue()
        assertEquals(original, h.engine.candidate("one")!!.evalId)
        repeat(3) { round ->
            h.engine.candidateDelivered(h.requests.last())
            h.tick(61); h.engine.evaluateDue()
            if (round < 2) assertTrue(h.repo.decisions.byThread("chat:main").isEmpty())
        }
        val decision = h.repo.decisions.byThread("chat:main").single()
        assertEquals("unavailable", decision.kind)
        assertEquals(listOf(Reason("timeout")), decision.reason)
        assertEquals(3, h.requests.size)
        assertEquals(3, h.released.size)
        assertNull(h.repo.threads.get("chat:main")!!.evaluating)
        assertNull(h.repo.threads.get("chat:main")!!.expired)
    }
    @Test fun processingPauseShiftsTheDeliveredDeadlineByThePauseDuration() {
        val h = Harness()
        h.engine.receive(h.trigger("one")); h.engine.evaluateDue()
        val original = h.requests.single()
        h.engine.candidateDelivered(original)
        val before = Instant.parse(h.repo.threads.get("chat:main")!!.evaluating!!.deadline)
        h.tick(30); h.paused = true; h.engine.evaluateDue()
        h.tick(300); h.engine.evaluateDue()
        assertEquals(original, h.engine.candidate("one")!!.evalId)
        h.paused = false; h.engine.evaluateDue()
        assertEquals(before.plusSeconds(300), Instant.parse(h.repo.threads.get("chat:main")!!.evaluating!!.deadline))
        h.tick(29); h.engine.evaluateDue()
        assertEquals(original, h.engine.candidate("one")!!.evalId)
        h.tick(1); h.engine.evaluateDue()
        assertNotEquals(original, h.engine.candidate("one")!!.evalId)
    }
    @Test fun pauseHoldsNewEvaluationsAndCompletedTicketResumeUntilTheNextPass() {
        val h = Harness()
        val id = h.accept()
        h.engine.report(id, WorkerReport("ready", "Done"))
        h.paused = true; h.tick(1)
        h.engine.receive(h.trigger("followup"))
        h.engine.receive(h.trigger("other", "side"))
        h.engine.evaluateDue()
        assertNotNull(h.repo.tickets.get(id)!!.ended)
        assertEquals(1, h.requests.size)
        h.paused = false; h.engine.evaluateDue()
        assertNull(h.repo.tickets.get(id)!!.ended)
        assertEquals(2, h.starts.size)
        assertEquals(2, h.requests.size)
        assertEquals(listOf("other"), h.engine.candidate("other")!!.triggers.map { it.id })
    }
    @Test fun revokedMandateDoesNotResumeAndReleasesTheHumanMessageToEval() {
        val h = Harness()
        val id = h.accept()
        h.engine.report(id, WorkerReport("ready", "Done"))
        h.validMandate = false; h.tick(1)
        h.engine.receive(h.trigger("followup"))
        assertNotNull(h.repo.tickets.get(id)!!.ended)
        assertTrue(h.repo.tickets.get(id)!!.undelivered.isEmpty())
        assertEquals(1, h.starts.size)
        assertTrue(h.repo.triggers.disposition("followup")!!.fanout.isEmpty())
        h.engine.evaluateDue()
        assertEquals(listOf("followup"), h.engine.candidate("followup")!!.triggers.map { it.id })
    }
    @Test fun sourceFilteringPersistsTheDispositionWithoutCreatingThreadsOrEvaluations() {
        val h = Harness()
        h.listened = false
        assertEquals("filtered", h.engine.receive(h.trigger("filtered")))
        h.engine.evaluateDue()
        assertNotNull(h.repo.triggers.get("filtered"))
        assertEquals(Reason("scope-disabled"), h.repo.triggers.disposition("filtered")!!.filtered)
        assertTrue(h.repo.threads.list().isEmpty())
        assertTrue(h.requests.isEmpty())
        assertEquals("duplicate", h.engine.receive(h.trigger("filtered")))
    }
    @Test fun inferredAcceptanceRequiresEnabledRulesAndDoesNotAuthorizeHumanStop() {
        val h = Harness()
        h.strength = "inferred"
        h.engine.receive(h.trigger("one")); h.engine.evaluateDue()
        refused("notExplicit") { h.engine.decide("one", h.outcome()) }
        assertTrue(h.repo.tickets.list().isEmpty())
        val decision = h.engine.decide("one", h.outcome().copy(rules = listOf("enabled")))
        val id = decision.ticketId!!
        h.tick(1); h.engine.receive(h.trigger("stop"))
        val stop = h.engine.decide("stop", Outcome.Stop(id, AssessmentReason.Words("Stop")))
        assertEquals("ignore", stop.kind)
        assertEquals(listOf(Reason("stopNotExplicit")), stop.reason)
        assertNull(h.repo.tickets.get(id)!!.ended)
    }
    @Test fun attentionIsKeptReplacedAndClearedAndOnlyTheCurrentQuestionCanBeSent() {
        val h = Harness()
        val id = h.accept()
        val first = h.engine.report(id, WorkerReport("progress", "Ask", "Which color?", askedBy = "one")).attention!!
        assertEquals(first, h.engine.report(id, WorkerReport("blocked", "Waiting")).attention)
        refused("notAttention") { h.engine.reply(ReplyRequest("attention", "Which size?", id, question = "Which size?")) }
        val second = h.engine.report(id, WorkerReport("progress", "Ask again", "Which size?")).attention!!
        assertEquals(listOf(key("attention-reply", first.id)), h.withdrawn)
        assertNull(second.triggerId)
        assertNull(h.engine.report(id, WorkerReport("progress", "Resolved", question = null, questionSpecified = true)).attention)
        assertEquals(listOf(key("attention-reply", first.id), key("attention-reply", second.id)), h.withdrawn)
    }
    @Test fun answersNeedAWorkerReportAndResultsReturnToTheStartingConversation() {
        val h = Harness()
        val id = h.accept()
        val asked = h.trigger("question").copy(channel = ChannelRef("chat", "another-conversation", mapOf("message" to "question")))
        h.tick(1); h.engine.receive(asked)
        refused("noAnswer") { h.engine.reply(ReplyRequest("answer", "Answer", triggerId = asked.id)) }
        refused("notReady") { h.engine.reply(ReplyRequest("result", "Done", ticketId = id)) }
        h.engine.report(id, WorkerReport("progress", "Answer", answers = asked.id))
        val first = h.engine.reply(ReplyRequest("answer", "Answer", triggerId = asked.id))
        assertEquals(asked.channel, h.sent.getValue(first.id).channel)
        assertFalse(first.reused)
        assertTrue(h.engine.reply(ReplyRequest("answer", "Answer", triggerId = asked.id)).reused)
        refused("noAnswer") { h.engine.reply(ReplyRequest("answer", "Different", triggerId = asked.id)) }
        h.engine.report(id, WorkerReport("ready", "Done"))
        val result = h.engine.reply(ReplyRequest("result", "Done", ticketId = id))
        assertEquals(h.repo.triggers.get("one")!!.channel, h.sent.getValue(result.id).channel)
    }
    @Test fun closingAnOwnThreadCanEndWorkWhileAnotherFollowIsStillOpen() {
        val h = Harness()
        val id = h.accept()
        val own = ThreadRef("chat", "own")
        h.engine.bindThread(id, ThreadRef("chat", "external"), false)
        h.engine.bindThread(id, own, true)
        h.engine.report(id, WorkerReport("ready", "Ready"))
        assertNull(h.repo.tickets.get(id)!!.ended)
        h.engine.threadClosed(own, "merged", h.time())
        val ticket = h.repo.tickets.get(id)!!
        assertEquals("merged", ticket.ended!!.outcome)
        assertNull(ticket.follows!!.single { !it.own }.closed)
        h.tick(1); h.engine.receive(h.trigger("resume"))
        assertNull(h.repo.tickets.get(id)!!.ended)
        assertEquals("merged", h.engine.report(id, WorkerReport("ready", "Answered")).ended!!.outcome)
    }
    @Test fun contextThreadsDoNotGrantAcknowledgementOrQuestionAuthority() {
        val h = Harness()
        val id = h.accept()
        h.engine.followForContext(id, ThreadRef("chat", "context"))
        h.engine.receive(h.trigger("context-input", "context"))
        refused("notReached") { h.engine.reply(ReplyRequest("acknowledgement", "On it", id, "context-input")) }
        refused("notAsker") { h.engine.report(id, WorkerReport("progress", "Ask", "Which?", askedBy = "context-input")) }
        assertNull(h.repo.tickets.get(id)!!.attention)
    }
    @Test fun hostInterruptionRequeuesDeliveredButUnreadInputsBeforeTheRecoveryNote() {
        val h = Harness()
        val id = h.accept()
        val old = h.repo.tickets.get(id)!!.assignments.single().id
        h.tick(1); h.engine.receive(h.trigger("followup"))
        val inputs = h.repo.tickets.get(id)!!.undelivered.toList()
        h.engine.inputsDelivered(id, old, inputs)
        h.engine.assignmentInterrupted(id, old)
        val after = h.repo.tickets.get(id)!!
        assertEquals(listOf("ended", "pending"), after.assignments.map { it.state })
        assertEquals(inputs.single(), after.undelivered.first())
        assertEquals("text", after.inputs.last().kind)
        assertTrue(after.inputs.last().text!!.contains("Do not repeat an already completed external operation"))
        assertEquals(2, h.starts.size)
    }
    @Test fun policyEffectsReachOnlyNamedLiveTicketsAndRestartAnInFlightEval() {
        val h = Harness()
        val first = h.accept()
        val second = h.accept("second", "side")
        h.engine.receive(h.trigger("third", "third")); h.engine.evaluateDue()
        val oldEval = h.engine.candidate("third")!!.evalId
        h.version = "v2"
        val effect: NativeData = mapOf("requesterAllowed" to false)
        h.engine.policyChanged("v1", "v2", mapOf(first to effect))
        assertEquals(effect, h.repo.tickets.get(first)!!.inputs.single().effect)
        assertTrue(h.repo.tickets.get(second)!!.inputs.isEmpty())
        assertEquals("unavailable", h.repo.decisions.byThread("chat:third").single().kind)
        h.engine.evaluateDue()
        assertNotEquals(oldEval, h.engine.candidate("third")!!.evalId)
        assertEquals("v2", h.engine.candidate("third")!!.policyVersion)
    }
    private fun refused(code: String, call: () -> Any?) {
        try { call(); fail("Expected $code") } catch (error: UserError) { assertEquals(code, error.code) }
    }
    private class Harness {
        val repo = MemoryRepositories()
        var instant = Instant.parse("2026-11-30T00:00:00Z")
        var version = "v1"
        var paused = false
        var validMandate = true
        var listened = true
        var strength = "explicit"
        val requests = mutableListOf<String>()
        val released = mutableListOf<String>()
        val starts = mutableListOf<Pair<String, String>>()
        val stops = mutableListOf<Pair<String, String>>()
        val sent = linkedMapOf<String, OutboundMessage>()
        val withdrawn = mutableListOf<String>()
        val engine = Engine(EngineOptions(repo, policy = { object : Policy {
            override val version get() = this@Harness.version
            override val paused get() = this@Harness.paused
            override val evalTimeoutMs = 60_000L
            override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>) =
                GateResult(true, strength, mapOf("via" to "addressed", "addressed" to "direct"))
            override fun revalidate(mandate: Mandate) = validMandate
            override fun admitsInferred(rules: List<String>) = "enabled" in rules
        } }, scope = SourceScope { _, _ -> ScopeResult(listened, reason = "scope-disabled") },
            assessor = object : Assessor {
                override fun request(candidate: Candidate) { requests.add(candidate.evalId) }
                override fun release(evalId: String) { released.add(evalId) }
            }, executor = object : Executor {
                override fun start(ticket: Ticket, assignment: Assignment) { starts.add(ticket.id to assignment.id) }
                override fun deliver(ticket: Ticket, assignment: Assignment) {}
                override fun stop(ticket: Ticket, assignment: Assignment, reason: String) { stops.add(ticket.id to assignment.id) }
            }, outbox = object : Outbox {
                override fun send(message: OutboundMessage) { sent.putIfAbsent(message.id, message) }
                override fun status(id: String) = if (id in sent) "pending" else null
                override fun withdraw(id: String) { withdrawn.add(id) }
            }, now = ::time))
        fun time() = instantTime(instant)
        fun tick(seconds: Long) { instant = instant.plusSeconds(seconds) }
        fun trigger(id: String, thread: String = "main") = Trigger(id, "chat", listOf(ThreadRef("chat", thread)),
            ActorRef("chat", "user"), true, time(), id, emptyMap(), "direct", ChannelRef("chat", thread, mapOf("message" to id)))
        fun outcome() = Outcome.Accept("Work", "Requested work", AssessmentReason.Words("Requested"), "Received")
        fun accept(id: String = "one", thread: String = "main"): String {
            engine.receive(trigger(id, thread)); engine.evaluateDue()
            val ticketId = engine.decide(id, outcome().copy(evalId = engine.candidate(id)!!.evalId)).ticketId!!
            engine.assignmentStarted(ticketId, repo.tickets.get(ticketId)!!.assignments.last().id)
            return ticketId
        }
    }
}
