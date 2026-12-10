package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantOriginal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.Assessor
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.Engine
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineOptions
import com.mindtravel.reduction.plugin.harness.superagent.core.Executor
import com.mindtravel.reduction.plugin.harness.superagent.core.GateResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outbox
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.ReplyRequest
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.followupOwners
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** Real production ingress/Engine/SQLite; only authenticated platform reads and ports are controlled. */
class SuperAgentAssistantIngressTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun ai01And03ReceiveExactlyThePersistedUserEventWithoutCreatingATicket() = fixture().use { h ->
        val original = h.user("message-1", "  比较论文 A 与 B。\n保留原始段落 🔬  ", withOriginal = true)
        val receipt = h.ingress.submit(original.ref, REQUEST_BRIEF)
        val stored = h.store.triggers.get(receipt.triggerId)!!
        assertEquals(AssistantReceiveResult.stored, receipt.received)
        assertEquals(REQUEST_BRIEF, stored.text)
        assertFalse("the user's words are not handed to the workspace", stored.text.contains(original.text.trim()))
        assertEquals(ActorRef("assistant", "library-owner"), stored.actor)
        assertTrue(stored.human)
        assertEquals("direct", stored.addressed)
        assertEquals("2026-12-01T00:00:00.000Z", stored.at)
        assertEquals(listOf(receipt.thread), stored.threads)
        assertEquals(original.ref.messageId, stored.channel!!.address.getValue("originMessageId"))
        assertEquals(original.ref.conversationId, stored.channel!!.address.getValue("conversationId"))
        val attachment = (stored.meta.getValue("attachments") as List<*>).single() as Map<*, *>
        assertEquals(original.originals.single().sha256, attachment["sha256"])
        assertEquals("paper.pdf", attachment["name"])
        assertEquals(1, h.receiveCalls)
        assertTrue(h.receivedUnderGrant)
        assertTrue(h.store.tickets.list().isEmpty())
        h.engine.evaluateDue()
        assertEquals(REQUEST_BRIEF, h.engine.candidate(receipt.triggerId)!!.triggers.single().text)
        assertTrue(h.starts.isEmpty())
        trace("stored", "AI01" to "Verified", "AI03" to "Stored", proof = JSONObject()
            .put("record", stored.toJson()).put("receivedUnderGrant", h.receivedUnderGrant)
            .put("hostMessageId", h.lastPresented!!.ref.messageId).put("hostRole", h.lastPresented!!.role.name))
    }

    @Test fun ai04PhoneAndDesktopResubmitOneStableMessageIdentity() = fixture().use { h ->
        val original = h.user("message-1", "Original request")
        val desktop = h.ingress.submit(original.ref, REQUEST_BRIEF)
        val before = h.store.triggers.get(desktop.triggerId)!!.toJson().toString()
        val phone = AssistantIngress(h.workspace, h.trustedHost, h.engine)
        val retry = phone.submit(original.ref, REQUEST_BRIEF)
        assertEquals(desktop.triggerId, retry.triggerId)
        assertEquals(desktop.thread, retry.thread)
        assertEquals(AssistantReceiveResult.duplicate, retry.received)
        assertEquals(before, h.store.triggers.get(desktop.triggerId)!!.toJson().toString())
        assertEquals(listOf(desktop.triggerId), h.store.threads.get(threadKey(desktop.thread))!!.pending)
        trace("duplicate", "AI01" to "Verified", "AI04" to "Duplicate", proof = JSONObject()
            .put("received", retry.received.name).put("pending", JSONArray(h.store.threads.get(threadKey(desktop.thread))!!.pending)))
    }

    @Test fun ai04IdentityRemainsIdempotentAfterReopeningTheCoreStore() {
        val root = directory.newFolder()
        val original: PersistedAssistantMessage
        val first: AssistantIngressReceipt
        Fixture(root).use { h -> original = h.user("message-1", "Resume after restart"); first = h.ingress.submit(original.ref, REQUEST_BRIEF) }
        Fixture(root).use { h ->
            val repeated = h.ingress.submit(original.ref, REQUEST_BRIEF)
            assertEquals(first.triggerId, repeated.triggerId)
            assertEquals(AssistantReceiveResult.duplicate, repeated.received)
            assertEquals(REQUEST_BRIEF, h.store.triggers.get(first.triggerId)!!.text)
            assertTrue(h.store.tickets.list().isEmpty())
        }
    }

    @Test fun tt01EachNewMessageInAConversationStartsItsOwnTopicAndTicket() = fixture().use { h ->
        val first = h.ingress.submit(h.user("one", "整理实验室工作区").ref, REQUEST_BRIEF)
        val second = h.ingress.submit(h.user("two", "合并报销状态").ref, REQUEST_BRIEF)
        assertNotEquals(first.thread, second.thread)
        h.engine.evaluateDue()
        assertEquals(2, h.assessments.size)
        assertEquals(listOf(first.triggerId), h.engine.candidate(first.triggerId)!!.triggers.map { it.id })
        assertEquals(listOf(second.triggerId), h.engine.candidate(second.triggerId)!!.triggers.map { it.id })
        h.accept(first.triggerId)
        h.accept(second.triggerId)
        assertEquals(2, h.store.tickets.list().size)
    }

    @Test fun tt03ALaterMessageLeavesAnEarlierTicketInputsUnchanged() = fixture().use { h ->
        val first = h.ingress.submit(h.user("one", "整理实验室工作区").ref, REQUEST_BRIEF)
        h.engine.evaluateDue()
        val ticketId = requireNotNull(h.accept(first.triggerId).ticketId)
        h.engine.assignmentStarted(ticketId, h.store.tickets.get(ticketId)!!.assignments.single().id)
        val before = h.store.tickets.get(ticketId)!!.inputs.map { it.toJson().toString() }
        val second = h.ingress.submit(h.user("two", "合并报销状态", atMillis = CLOCK + 1000).ref, REQUEST_BRIEF)
        h.engine.evaluateDue()
        val after = h.store.tickets.get(ticketId)!!.inputs.map { it.toJson().toString() }
        assertEquals(before, after)
        assertNotEquals(first.thread, second.thread)
    }

    @Test fun ai03DifferentEventsWithIdenticalTextRemainDistinctAndOpenSeparateTopics() = fixture().use { h ->
        val first = h.ingress.submit(h.user("one", "Same text").ref, REQUEST_BRIEF)
        val second = h.ingress.submit(h.user("two", "Same text").ref, REQUEST_BRIEF)
        assertNotEquals(first.triggerId, second.triggerId)
        assertNotEquals(first.thread, second.thread)
        h.engine.evaluateDue()
        assertEquals(2, h.assessments.size)
        assertEquals(listOf(first.triggerId), h.engine.candidate(first.triggerId)!!.triggers.map { it.id })
        assertEquals(listOf(second.triggerId), h.engine.candidate(second.triggerId)!!.triggers.map { it.id })
        h.accept(first.triggerId)
        h.accept(second.triggerId)
        assertEquals(2, h.store.tickets.list().size)
    }

    @Test fun ai03FollowupUsesTheOriginalSubscriptionAndReadyCompletesWithoutAddedApproval() = fixture().use { h ->
        val first = h.ingress.submit(h.user("one", "Analyze the paper").ref, REQUEST_BRIEF)
        h.engine.evaluateDue()
        val decision = h.accept(first.triggerId)
        val ticketId = decision.ticketId!!
        h.engine.assignmentStarted(ticketId, h.store.tickets.get(ticketId)!!.assignments.single().id)
        h.clock = "2026-12-01T00:00:01.000Z"
        val followup = h.ingress.submit(h.user("two", "Focus on the experiment", atMillis = CLOCK + 1000).ref, REQUEST_BRIEF, first.thread)
        h.engine.evaluateDue()
        assertEquals(1, h.assessments.size)
        assertEquals(listOf(ticketId), followupOwners(h.store.triggers.get(followup.triggerId)!!, h.store))
        assertEquals(followup.triggerId, h.store.tickets.get(ticketId)!!.inputs.single().triggerId)
        assertEquals(1, h.store.tickets.list().size)
        h.engine.inputsRead(ticketId, h.store.tickets.get(ticketId)!!.inputs.map { it.id })
        h.clock = "2026-12-01T00:00:02.000Z"
        val completed = h.engine.report(ticketId, WorkerReport("ready", "Completed"))
        assertEquals("completed", completed.ended!!.outcome)
        val reply = h.engine.reply(ReplyRequest("result", "Result", ticketId))
        assertEquals(first.thread.id, h.sent.getValue(reply.id).channel.thread)
        assertEquals("one", h.sent.getValue(reply.id).channel.address.getValue("originMessageId"))
    }

    @Test fun tt02AndTt04AnAnswerGoesOnlyToTheTopicOfTheWorkThatAsked() = fixture().use { h ->
        val first = h.ingress.submit(h.user("one", "Research A").ref, REQUEST_BRIEF)
        val second = h.ingress.submit(h.user("two", "Research B").ref, REQUEST_BRIEF)
        h.engine.evaluateDue()
        val ticketA = h.accept(first.triggerId).ticketId!!
        val ticketB = h.accept(second.triggerId).ticketId!!
        h.engine.assignmentStarted(ticketA, h.store.tickets.get(ticketA)!!.assignments.single().id)
        h.engine.assignmentStarted(ticketB, h.store.tickets.get(ticketB)!!.assignments.single().id)
        val inputsA = h.store.tickets.get(ticketA)!!.inputs.size
        val inputsB = h.store.tickets.get(ticketB)!!.inputs.map { it.toJson().toString() }
        val answer = h.ingress.submit(h.user("answer-a", "Use the first row", atMillis = CLOCK + 1000).ref, REQUEST_BRIEF, first.thread)
        h.engine.evaluateDue()
        assertEquals(inputsA + 1, h.store.tickets.get(ticketA)!!.inputs.size)
        assertEquals(answer.triggerId, h.store.tickets.get(ticketA)!!.inputs.last().triggerId)
        assertEquals(inputsB, h.store.tickets.get(ticketB)!!.inputs.map { it.toJson().toString() })
        assertEquals(listOf(ticketA), followupOwners(h.store.triggers.get(answer.triggerId)!!, h.store))
    }

    @Test fun legacyConversationThreadKeepsItsWorkAnswerableButDoesNotReceiveNewMessages() = fixture().use { h ->
        val original = h.user("legacy-origin", "Legacy request")
        val legacy = AssistantIngress.legacyThread(original.ref)
        val legacyReceipt = h.ingress.submit(original.ref, REQUEST_BRIEF, legacy)
        assertEquals(legacy, legacyReceipt.thread)
        h.engine.evaluateDue()
        val ticket = h.accept(legacyReceipt.triggerId).ticketId!!
        h.engine.assignmentStarted(ticket, h.store.tickets.get(ticket)!!.assignments.single().id)
        val inputs = h.store.tickets.get(ticket)!!.inputs.map { it.toJson().toString() }
        val fresh = h.ingress.submit(h.user("fresh", "Unrelated new message").ref, REQUEST_BRIEF)
        h.engine.evaluateDue()
        assertEquals(inputs, h.store.tickets.get(ticket)!!.inputs.map { it.toJson().toString() })
        assertNotEquals(legacy, fresh.thread)
        val answer = h.ingress.submit(h.user("legacy-answer", "Continue the old work").ref, REQUEST_BRIEF, legacy)
        h.engine.evaluateDue()
        assertEquals(answer.triggerId, h.store.tickets.get(ticket)!!.inputs.last().triggerId)
        assertTrue(AssistantIngress.acceptsTopic(original.ref, legacy.id))
        assertTrue(AssistantIngress.acceptsTopic(original.ref, AssistantIngress.thread(original.ref).id))
        assertFalse(AssistantIngress.acceptsTopic(original.ref, fresh.thread.id))
    }

    @Test fun ai03DifferentLibrariesCannotCollideOnALocalMessageId() = fixture().use { h ->
        val a = h.user("same-id", "Library A", libraryId = "library-a")
        val b = h.user("same-id", "Library B", libraryId = "library-b")
        val first = h.ingress.submit(a.ref, REQUEST_BRIEF)
        val second = h.ingress.submit(b.ref, REQUEST_BRIEF)
        assertNotEquals(first.triggerId, second.triggerId)
        assertNotEquals(first.thread, second.thread)
        assertEquals(2, h.store.triggersForTest().size)
    }

    @Test fun ai03IndependentConversationsKeepDistinctThreads() = fixture().use { h ->
        val first = h.ingress.submit(h.user("one", "First", conversationId = "conversation-a").ref, REQUEST_BRIEF)
        val second = h.ingress.submit(h.user("two", "Second", conversationId = "conversation-b").ref, REQUEST_BRIEF)
        assertNotEquals(first.thread, second.thread)
        h.engine.evaluateDue()
        assertEquals(2, h.assessments.size)
        assertEquals(listOf(first.triggerId), h.engine.candidate(first.triggerId)!!.triggers.map { it.id })
        assertEquals(listOf(second.triggerId), h.engine.candidate(second.triggerId)!!.triggers.map { it.id })
    }

    @Test fun ai05FilteredSourceReturnsTheCoreResultAndCreatesNoCandidate() = fixture().use { h ->
        val original = h.user("one", "Stored but filtered")
        h.listened = false
        val receipt = h.ingress.submit(original.ref, REQUEST_BRIEF)
        assertEquals(AssistantReceiveResult.filtered, receipt.received)
        assertEquals(Reason("assistant-disabled"), h.store.triggers.disposition(receipt.triggerId)!!.filtered)
        assertNotNull(h.store.triggers.get(receipt.triggerId))
        h.engine.evaluateDue()
        assertNull(h.engine.candidate(receipt.triggerId))
        assertTrue(h.store.threads.list().isEmpty())
        trace("filtered", "AI01" to "Verified", "AI05" to "Filtered", proof = h.store.triggers.disposition(receipt.triggerId)!!.toJson())
    }

    @Test fun ai02RevokedPermissionRejectsEvenAReplayBeforeEnteringCore() = fixture().use { h ->
        val original = h.user("one", "Original")
        h.ingress.submit(original.ref, REQUEST_BRIEF)
        h.allowed = false
        rejects<SecurityException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        assertEquals(1, h.receiveCalls)
        assertEquals(1, h.store.triggersForTest().size)
        trace("refused", "AI02" to "Rejected", proof = JSONObject().put("allowed", h.allowed)
            .put("receiveCallsBeforeReplay", 1).put("receiveCallsAfterReplay", h.receiveCalls)
            .put("storedEventCount", h.store.triggersForTest().size))
    }

    @Test fun ai02RemountedWorkspaceCannotUseAnEarlierIngressBinding() = fixture().use { h ->
        val original = h.user("one", "Original")
        h.currentWorkspace = h.workspace.copy(bindingId = "new-binding")
        rejects<SecurityException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        assertEquals(0, h.receiveCalls)
        assertTrue(h.store.triggersForTest().isEmpty())
    }

    @Test fun ai02UnauthenticatedPhoneCannotClaimAnExistingOriginal() = fixture().use { h ->
        val original = h.user("one", "Original")
        h.authenticated = false
        rejects<SecurityException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        assertEquals(0, h.receiveCalls)
        assertTrue(h.store.triggersForTest().isEmpty())
    }

    @Test fun ai02AReferenceToAMissingPersistedMessageCannotCreateATrigger() = fixture().use { h ->
        rejects<SecurityException> { h.ingress.submit(AssistantMessageRef("library-a", "conversation-a", "missing"), REQUEST_BRIEF) }
        assertEquals(0, h.receiveCalls)
        assertTrue(h.store.triggersForTest().isEmpty())
    }

    @Test fun ai02ChangedOriginalBytesAreRefusedBeforeCoreSubmission() = fixture().use { h ->
        val original = h.user("one", "Read this original", withOriginal = true)
        File(h.root, "original.bin").writeText("Modified bytes")
        rejects<SecurityException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        assertEquals(0, h.receiveCalls)
        assertTrue(h.store.triggersForTest().isEmpty())
    }

    @Test fun ai06AHostReturningAnotherMessageFailsBeforeReceive() = fixture().use { h ->
        val original = h.user("one", "Requested")
        h.afterRead = { it.copy(ref = it.ref.copy(messageId = "another-message")) }
        rejects<IllegalArgumentException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        assertEquals(0, h.receiveCalls)
        assertTrue(h.store.triggersForTest().isEmpty())
        trace("identity", "AI01" to "Verified", "AI06" to "Rejected", proof = JSONObject()
            .put("requested", original.ref.messageId).put("returned", h.lastPresented!!.ref.messageId).put("receiveCalls", h.receiveCalls))
    }

    @Test fun ai06AssistantAndSystemMessagesCannotBecomeHumanTriggers() = fixture().use { h ->
        for (role in listOf(AssistantMessageRole.ASSISTANT, AssistantMessageRole.SYSTEM, AssistantMessageRole.TOOL)) {
            val original = h.user(role.name, "Generated message", role = role)
            rejects<IllegalArgumentException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        }
        assertEquals(0, h.receiveCalls)
        assertTrue(h.store.triggersForTest().isEmpty())
    }

    @Test fun aFailedCoreTransactionPropagatesAndRetainsNoPartialEvent() = fixture().use { h ->
        val original = h.user("one", "Original")
        h.failEmit = true
        rejects<IllegalStateException> { h.ingress.submit(original.ref, REQUEST_BRIEF) }
        assertTrue(h.store.triggersForTest().isEmpty())
        assertTrue(h.store.threads.list().isEmpty())
        trace("rollback", "AI01" to "Verified", "AI07" to "Rejected", proof = JSONObject()
            .put("receiveCalls", h.receiveCalls).put("receivedUnderGrant", h.receivedUnderGrant)
            .put("storedEventCount", h.store.triggersForTest().size).put("threadCount", h.store.threads.list().size))
        h.failEmit = false
        assertEquals(AssistantReceiveResult.stored, h.ingress.submit(original.ref, REQUEST_BRIEF).received)
    }

    private fun fixture() = Fixture(directory.newFolder())
    private fun trace(name: String, vararg edges: Pair<String, String>, proof: JSONObject) {
        System.getProperty("assistantIngressEvidence")?.let { directory ->
            val output = File(directory).apply { mkdirs() }
            File(output, "$name.json").writeText(JSONObject().put("scenario", name)
                .put("trace", JSONArray(edges.map { (event, state) ->
                    JSONObject().put("event", event).put("state", state).put("proof", proof)
                })).toString(2))
        }
    }
    private inline fun <reified T : Throwable> rejects(action: () -> Unit) {
        try { action() } catch (failure: Throwable) {
            if (failure is T) return
            throw AssertionError("Expected " + T::class.java.name + ", got " + failure, failure)
        }
        fail("Expected " + T::class.java.name)
    }
    private fun Store.triggersForTest() = read.recentTriggers(limit = 100)

    /** Fixture messages are independently persisted, then read through the trusted host boundary. */
    private class Fixture(val root: File) : AutoCloseable {
        val store = Store(JdbcSqliteDatabase(File(root, "superagent.sqlite3")))
        private val messages = JdbcSqliteDatabase(File(root, "messages.sqlite3"))
        val workspace = AssistantWorkspaceRef("research", "research-binding-1")
        var currentWorkspace = workspace
        var allowed = true
        var authenticated = true
        var listened = true
        var failEmit = false
        var clock = "2026-12-01T00:00:00.000Z"
        var afterRead: (PersistedAssistantMessage) -> PersistedAssistantMessage = { it }
        var lastPresented: PersistedAssistantMessage? = null
        var receiveCalls = 0
        var receivedUnderGrant = false
        val assessments = mutableListOf<Candidate>()
        val starts = mutableListOf<String>()
        val sent = linkedMapOf<String, OutboundMessage>()
        private val grantLock = Any()

        init { messages.transaction { it.execute("CREATE TABLE IF NOT EXISTS message(library TEXT,conversation TEXT,id TEXT,role TEXT,actor TEXT,at INTEGER,body TEXT,originals TEXT,PRIMARY KEY(library,id))") } }

        val engine = Engine(EngineOptions(store, policy = { object : Policy {
            override val version = "v1"
            override val paused = false
            override val evalTimeoutMs = 60_000L
            override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>) =
                GateResult(true, "explicit", mapOf("via" to "addressed", "addressed" to "direct", "sender" to "library-owner", "source" to "assistant"))
            override fun revalidate(mandate: Mandate) = true
            override fun admitsInferred(rules: List<String>) = false
        } }, scope = SourceScope { _, _ -> ScopeResult(listened, reason = "assistant-disabled") },
            assessor = object : Assessor { override fun request(candidate: Candidate) { assessments.add(candidate) } },
            executor = object : Executor {
                override fun start(ticket: Ticket, assignment: Assignment) { starts.add(assignment.id) }
                override fun deliver(ticket: Ticket, assignment: Assignment) {}
                override fun stop(ticket: Ticket, assignment: Assignment, reason: String) {}
            }, outbox = object : Outbox {
                override fun send(message: OutboundMessage) { sent.putIfAbsent(message.id, message) }
                override fun status(id: String) = if (id in sent) "pending" else null
                override fun withdraw(id: String) {}
            }, now = { clock }, emit = { if (failEmit) error("Transactional event failed") }))

        val trustedHost = object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                                    accept: (PersistedAssistantMessage) -> T): T = synchronized(grantLock) {
                if (!authenticated || !allowed || workspace != currentWorkspace) throw SecurityException("Current caller or workspace grant refused")
                val original = messages.withSession { db ->
                    val row = db.query("SELECT conversation,role,actor,at,body,originals FROM message WHERE library=? AND id=?",
                        reference.libraryId, reference.messageId).singleOrNull() ?: throw SecurityException("Persisted message missing")
                    if (row.text(0) != reference.conversationId) throw SecurityException("Conversation does not own this message")
                    val files = JSONArray(row.text(5))
                    PersistedAssistantMessage(reference, AssistantMessageRole.valueOf(row.text(1)), row.text(2), row.long(3), row.text(4),
                        (0 until files.length()).map { index -> files.getJSONObject(index).let { file ->
                            AssistantOriginal(file.getString("id"), file.getString("name"), file.getString("mediaType"), file.getString("sha256"))
                        } })
                }
                for (file in original.originals) {
                    if (file.id != "original-1" || digest(File(root, "original.bin").readBytes()) != file.sha256)
                        throw SecurityException("Original bytes changed")
                }
                val presented = afterRead(original)
                lastPresented = presented
                accept(presented)
            }
        }
        val ingress = AssistantIngress(workspace, trustedHost) { trigger ->
            receiveCalls++
            receivedUnderGrant = java.lang.Thread.holdsLock(grantLock)
            check(receivedUnderGrant)
            engine.receive(trigger)
        }
        fun user(id: String, body: String, libraryId: String = "library-a", conversationId: String = "conversation-a",
                 atMillis: Long = CLOCK, withOriginal: Boolean = false, role: AssistantMessageRole = AssistantMessageRole.USER): PersistedAssistantMessage {
            val originals = if (withOriginal) {
                val bytes = "Isolated original bytes".toByteArray()
                File(root, "original.bin").writeBytes(bytes)
                listOf(AssistantOriginal("original-1", "paper.pdf", "application/pdf", digest(bytes)))
            } else emptyList()
            val value = PersistedAssistantMessage(AssistantMessageRef(libraryId, conversationId, id), role, "library-owner", atMillis, body, originals)
            val files = JSONArray(originals.map { file -> JSONObject().put("id", file.id).put("name", file.name)
                .put("mediaType", file.mediaType).put("sha256", file.sha256) })
            messages.transaction { it.execute("INSERT INTO message VALUES(?,?,?,?,?,?,?,?)",
                libraryId, conversationId, id, role.name, value.actorId, atMillis, body, files.toString()) }
            return value
        }
        fun outcome() = Outcome.Accept("Analyze paper", "Original request", AssessmentReason.Words("Explicit request"))
        fun accept(id: String) = engine.decide(id, outcome().copy(evalId = engine.candidate(id)!!.evalId))
        override fun close() { store.close(); messages.close() }
    }

    private companion object {
        const val CLOCK = 1_796_083_200_000L
        const val REQUEST_BRIEF = "把实验室这次的报销单据整理清楚，写成一份可以直接交给财务的完整说明。"
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
