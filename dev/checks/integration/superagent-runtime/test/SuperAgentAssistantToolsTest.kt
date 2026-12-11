package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantSubmission
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantToolsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceChoice
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.PersistedAssistantMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.superAgentResultRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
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
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Real tools, AssistantIngress, Engine and SQLite; only authenticated platform I/O is controlled. */
class SuperAgentAssistantToolsTest {
    @get:Rule val directory = TemporaryFolder()
    private val SEND_ARGS = JSONObject().put("project", "实验室").put("brief", BRIEF).toString()

    @Test fun declarationsExposeOnlyWorkspaceSelectionAndReadQuery() = fixture().use { h ->
        val tools = h.adapter.tools
        assertEquals(listOf("send_request", "read_result", "ask_workspace", "search_cards", "read_card"), tools.map { it.spec.name })
        assertEquals(listOf("project", "brief", "attachments"), tools[0].spec.parameters.map { it.name })
        assertEquals(listOf("project", "query", "reference"), tools[1].spec.parameters.map { it.name })
        assertEquals(listOf("实验室"), tools[0].spec.parameters.first { it.name == "project" }.choices)
        assertSame(tools, h.adapter.binding.tools)
        val answer = "Finished. [A real link](card://original)"
        assertEquals(answer, h.adapter.binding.completeReply(answer))
        assertEquals(0, h.submitCalls)
    }

    @Test fun ws03ProjectDescriptionCarriesEachWorkspaceSummaryAndKeepsSendRequestShape() {
        val choices = listOf(
            AssistantWorkspaceChoice("实验室", AssistantWorkspaceRef("research", "binding-1"),
                "实验室的财务材料，可读写文件"),
            AssistantWorkspaceChoice("personal", AssistantWorkspaceRef("personal", "binding-2"),
                "用户的个人信息和全部卡片都在这里。做完的事要记成卡片，把成果作为附件交到这里"))
        val host = object : AssistantToolsHost {
            override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                                attachments: List<com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment>) = error("not used")
            override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject = error("not used")
        }
        val adapter = AssistantTools(AssistantMessageRef("library-a", "assistant-main", "message"),
            choices, host, defaultSubmitProject = "personal")
        val send = adapter.tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
        assertEquals(listOf("project", "brief", "attachments"), send.spec.parameters.map { it.name })
        val description = send.spec.parameters.first { it.name == "project" }.description
        assertTrue(description, description.contains("实验室：实验室的财务材料，可读写文件"))
        assertTrue(description, description.contains("personal：用户的个人信息和全部卡片都在这里。做完的事要记成卡片，把成果作为附件交到这里"))
        assertTrue(description, description.contains("Choose the workspace whose summary matches"))
        assertTrue(description, description.contains("Use personal when none clearly matches."))
        val read = adapter.tools.single { it.spec.name == AssistantTools.READ_RESULT }
        assertTrue(read.spec.parameters.single { it.name == "project" }.description
            .contains("实验室：实验室的财务材料，可读写文件"))
    }

    @Test fun superAgentAssistantDeclaresExactlyTheFourReadOnlyConversationTools() = fixture().use { h ->
        val names = h.adapter.tools.map { it.spec.name }
        assertEquals(listOf("send_request", "read_result", "ask_workspace", "search_cards", "read_card"), names)
        assertTrue("No card write tool may be exposed",
            names.none { it in setOf("card", "organize_cards", "write_card", "create_card", "import_cards") })
    }

    /** docs/plugin/harness/assistant-live-conversation.md: what the assistant can do is what its tools can do. */
    @Test fun theAssistantReadsAndAsksItselfAndCanOnlyHandOverWhatChangesSomething() = fixture().use { h ->
        val names = h.adapter.tools.map { it.spec.name }
        assertTrue("Web search is workspace work", "web_search" !in names)
        assertTrue("Running and writing are workspace work",
            names.none { it in setOf("bash", "shell", "write_file", "edit_file", "apply_patch") })
        val ask = h.adapter.tools.single { it.spec.name == "read_result" }.spec
        assertEquals("With only a project the question is: what is this workspace doing now",
            listOf("project"), ask.parameters.filter { it.required }.map { it.name })
        assertTrue(ask.description, ask.description.contains("starts no work"))
    }

    /** LC03/LC08: asking how a request is going answers from the store and files nothing new. */
    @Test fun lc03AskingAboutProgressAnswersFromTheRecordsAndCreatesNoRequest() = fixture().use { h ->
        h.send.execute(SEND_ARGS)
        val picture = JSONObject(h.read.execute(ARGS)).getJSONObject("result")
        assertNull("With only a project the question is the whole current picture", h.lastQuery)
        assertTrue("The picture lists what the workspace holds", picture.has("tickets") && picture.has("triggers"))
        assertEquals("The request just handed over is in the picture",
            BRIEF, picture.getJSONArray("triggers").getJSONObject(0).getString("text"))
        assertEquals("Asking hands nothing over", 1, h.submitCalls)
        assertEquals("Asking files no request", 1, h.store.read.recentTriggers().size)
    }

    @Test fun readCardReturnsAnAuthorizedCardBodyAndLeavesTheLibraryUnchanged() = fixture().use { h ->
        val before = h.cards.list()
        val read = JSONObject(h.adapter.tools.single { it.spec.name == "read_card" }
            .execute(JSONObject().put("card_ref", AUTHORIZED_CARD).toString()))
        assertEquals("SA-B04: the retained card-reading path must actually execute", "found", read.getString("status"))
        assertEquals("SA-B04: the authorised card body must be returned", AUTHORIZED_BODY, read.getString("text"))
        assertEquals("SA-B04: reading a named card must not submit a task", 0, h.submitCalls)
        assertEquals("SA-B04: reading must leave the library unchanged", before, h.cards.list())
    }

    @Test fun searchAndReadNeverExposeAnUnauthorizedOrPrivateCard() = fixture().use { h ->
        val search = JSONObject(h.adapter.tools.single { it.spec.name == "search_cards" }
            .execute(JSONObject().put("query", "私密").toString()))
        assertEquals("SA-B05: the retained card permission boundary must reject an unnamed card", "not_found", search.getString("status"))
        assertFalse("SA-B05: denial must not expose the private card body", search.toString().contains(PRIVATE_BODY))
        for (reference in listOf(PRIVATE_CARD, "不存在/无名卡")) {
            val read = JSONObject(h.adapter.tools.single { it.spec.name == "read_card" }
                .execute(JSONObject().put("card_ref", reference).toString()))
            assertEquals("SA-B05: denial must not reach the reader", "not_found", read.getString("status"))
            assertFalse("SA-B05: denial must not expose the private card body", read.toString().contains(PRIVATE_BODY))
        }
    }

    @Test fun at01And04SubmitOnlyTheBoundOriginalAndReturnReceiptNotAcceptance() = fixture().use { h ->
        h.notifications = true
        val outcome = h.send.executeWithOutcome(SEND_ARGS)
        val result = JSONObject(outcome.text)
        val saved = h.store.triggers.get(result.getString("triggerId"))!!
        assertEquals(AssistantTools.PROTOCOL, result.getString("protocol"))
        assertEquals("stored", result.getString("received"))
        assertEquals("实验室", result.getString("project"))
        assertEquals(h.reference, h.submittedReference)
        assertEquals(BRIEF, saved.text)
        assertFalse("the user's words are not handed over", saved.text.contains(ORIGINAL.trim()))
        assertEquals(ActorRef("assistant", "persisted-owner"), saved.actor)
        assertEquals(h.reference.messageId, saved.channel!!.address.getValue("originMessageId"))
        assertEquals(AssistantIngress.thread(h.reference).id, result.getJSONObject("thread").getString("id"))
        assertEquals(h.choices.single().workspace.superAgentResultRef("trigger/" + saved.id),
            WorkspaceResultRef.fromJson(result.getJSONObject("requestReference")))
        assertFalse(result.has("ticket"))
        assertFalse(result.has("accepted"))
        assertFalse(result.has("completed"))
        assertTrue(h.store.tickets.list().isEmpty())
        assertTrue(outcome.awaitingNotification)
        assertEquals("实验室", outcome.notificationProject)
        trace("stored", "AT01" to "Submitting", "AT04" to "Stored", proof = result
            .put("persisted", saved.toJson()).put("ticketCount", h.store.tickets.list().size))
    }

    @Test fun at05ASecondDeviceToolReplaysTheSameOriginal() = fixture().use { h ->
        val first = JSONObject(h.send.execute(SEND_ARGS))
        val second = AssistantTools(h.reference, h.choices, h.host).tools.first()
        val retry = JSONObject(second.execute(SEND_ARGS))
        assertEquals("duplicate", retry.getString("received"))
        assertEquals(first.getString("triggerId"), retry.getString("triggerId"))
        assertEquals(1, h.store.read.recentTriggers().size)
        assertEquals(BRIEF, h.store.read.recentTriggers().single().text)
        assertTrue(h.store.tickets.list().isEmpty())
        trace("duplicate", "AT01" to "Submitting", "AT05" to "Duplicate", proof = retry
            .put("storedCount", h.store.read.recentTriggers().size))
    }

    @Test fun theStoredRequestIsTheBriefAndRepeatingItIsDuplicate() = fixture().use { h ->
        val first = JSONObject(h.send.execute(SEND_ARGS))
        val stored = h.store.read.recentTriggers().single()
        assertEquals(BRIEF, stored.text)
        assertFalse("the user's saved words are not handed to the workspace", stored.text.contains(ORIGINAL.trim()))
        val retry = JSONObject(h.send.execute(SEND_ARGS))
        assertEquals("duplicate", retry.getString("received"))
        assertEquals(first.getString("triggerId"), retry.getString("triggerId"))
        assertEquals(1, h.store.read.recentTriggers().size)
        assertEquals(BRIEF, h.store.read.recentTriggers().single().text)
    }

    @Test fun at06FilteredIsNotReportedAsWaitingOrAccepted() = fixture().use { h ->
        h.listened = false
        val outcome = h.send.executeWithOutcome(SEND_ARGS)
        val result = JSONObject(outcome.text)
        assertEquals("filtered", result.getString("received"))
        assertFalse(outcome.awaitingNotification)
        assertNull(outcome.notificationProject)
        val disposition = h.store.triggers.disposition(result.getString("triggerId"))!!
        assertEquals(Reason("source-disabled"), disposition.filtered)
        assertTrue(h.store.threads.list().isEmpty())
        trace("filtered", "AT01" to "Submitting", "AT06" to "Filtered", proof = result
            .put("disposition", disposition.toJson()).put("awaitingNotification", outcome.awaitingNotification))
    }

    @Test fun at02And08ReadReturnsActualSnapshotWithoutSubmissionOrUuidParsing() = fixture().use { h ->
        val submitted = JSONObject(h.send.execute(SEND_ARGS))
        val triggerId = submitted.getString("triggerId")
        assertFalse(triggerId.contains("-"))
        val read = JSONObject(h.read.execute(JSONObject().put("project", "实验室").put("query", triggerId).toString()))
        assertEquals(AssistantTools.PROTOCOL, read.getString("protocol"))
        assertEquals(triggerId, h.lastQuery)
        assertEquals(BRIEF, read.getJSONObject("result").getJSONArray("triggers").getJSONObject(0).getString("text"))
        assertEquals(1, h.submitCalls)
        assertEquals(1, h.store.read.recentTriggers().size)
        assertFalse(read.has("received"))
        assertFalse(read.has("ticket"))
        h.read.execute(JSONObject().put("project", "实验室").put("query", "raw/ref:非UUID 查询").toString())
        assertEquals("raw/ref:非UUID 查询", h.lastQuery)
        h.read.execute(ARGS)
        assertNull(h.lastQuery)
        trace("read", "AT02" to "Reading", "AT08" to "Read", proof = read
            .put("submitCalls", h.submitCalls).put("storedCount", h.store.read.recentTriggers().size))
    }

    @Test fun at03UnknownLegacyAndSourceFieldsFailBeforeHostCall() = fixture().use { h ->
        val sourceOrLegacy = listOf("message", "text", "actor", "human", "libraryId", "conversationId",
            "messageId", "goal", "reportPage", "ticket", "reply_ref", "use_reply", "query")
        for (field in sourceOrLegacy) {
            val failure = rejects<ToolProblem> { h.send.execute(JSONObject().put("project", "实验室").put("brief", BRIEF).put(field, "injected").toString()) }
            assertEquals("invalid_arguments", failure.code)
        }
        val forgedOrigin = rejects<ToolProblem> { h.send.execute(JSONObject().put("project", "实验室").put("brief", BRIEF)
            .put("originMessageId", "forged-origin").toString()) }
        assertEquals("SA-B02: model-supplied origin identity is not a public tool parameter", "invalid_arguments", forgedOrigin.code)
        assertEquals("SA-B02: rejection must precede dispatch", 0, h.submitCalls)
        val forgedActor = rejects<ToolProblem> { h.send.execute(JSONObject().put("project", "实验室").put("brief", BRIEF)
            .put("actor", "human").toString()) }
        assertEquals("SA-B03: actor identity must come from the host", "invalid_arguments", forgedActor.code)
        assertEquals("SA-B03: rejection must precede dispatch", 0, h.submitCalls)
        for (arguments in listOf("{}", "[]", "null", "{} {}", "{\"project\":42}",
            "{\"project\":\"missing\"}", "{\"project\":null}")) {
            rejects<ToolProblem> { h.send.execute(arguments) }
        }
        rejects<ToolProblem> { h.read.execute(JSONObject().put("project", "实验室").put("query", JSONObject.NULL).toString()) }
        rejects<ToolProblem> { h.read.execute(JSONObject().put("project", "实验室").put("query", true).toString()) }
        rejects<ToolProblem> { h.read.execute(JSONObject().put("project", "实验室").put("messageId", "foreign").toString()) }
        val workspace = h.choices.single().workspace
        val reference = workspace.superAgentResultRef("trigger/example").toJson()
        rejects<ToolProblem> { h.read.execute(JSONObject(ARGS).put("query", "also search").put("reference", reference).toString()) }
        rejects<ToolProblem> { h.read.execute(JSONObject(ARGS).put("reference", reference.put("workspaceIdentity", "other")).toString()) }
        assertEquals(0, h.submitCalls)
        assertEquals(0, h.readCalls)
        assertTrue(h.store.read.recentTriggers().isEmpty())
        trace("invalid", "AT03" to "Rejected", proof = JSONObject().put("submitCalls", h.submitCalls)
            .put("readCalls", h.readCalls).put("storedCount", h.store.read.recentTriggers().size))
    }

    @Test fun at07RevocationAfterCatalogRejectsSubmissionBeforeCommit() = fixture().use { h ->
        h.allowed = false
        val failure = rejects<SecurityException> { h.send.execute(SEND_ARGS) }
        assertTrue(h.store.read.recentTriggers().isEmpty())
        assertEquals(1, h.submitCalls)
        trace("submit-revoked", "AT01" to "Submitting", "AT07" to "Rejected", proof = JSONObject()
            .put("error", failure.message).put("storedCount", h.store.read.recentTriggers().size))
    }

    @Test fun at09RevocationAfterCatalogRefusesReadingExistingData() = fixture().use { h ->
        h.send.execute(SEND_ARGS)
        h.allowed = false
        val failure = rejects<SecurityException> { h.read.execute(ARGS) }
        assertEquals(1, h.readCalls)
        assertEquals(0, h.completedReads)
        assertEquals(1, h.store.read.recentTriggers().size)
        trace("read-revoked", "AT02" to "Reading", "AT09" to "Rejected", proof = JSONObject()
            .put("error", failure.message).put("completedReads", h.completedReads))
    }

    @Test fun at07WrongWorkspaceTriggerOrThreadReceiptCannotBecomeToolSuccess() = fixture().use { h ->
        val actual = h.ingress.submit(h.reference, BRIEF)
        val bad = listOf(actual.copy(workspace = actual.workspace.copy(bindingId = "new-mount")),
            actual.copy(triggerId = "other-event"), actual.copy(thread = ThreadRef("assistant", "other-conversation")))
        for (receipt in bad) {
            val host = object : AssistantToolsHost {
                override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                                    attachments: List<com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment>) = AssistantSubmission(receipt, false)
                override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject =
                    error("Unexpected read")
            }
            val tool = AssistantTools(h.reference, h.choices, host).tools.first()
            assertEquals("invalid_host_receipt", rejects<ToolProblem> { tool.execute(SEND_ARGS) }.code)
        }
        assertEquals(1, h.store.read.recentTriggers().size)
    }

    @Test fun notificationWaitingRequiresExplicitHostRegistration(): Unit = fixture().use { h ->
        assertFalse(h.send.executeWithOutcome(SEND_ARGS).awaitingNotification)
        h.notifications = true
        assertTrue(h.send.executeWithOutcome(SEND_ARGS).awaitingNotification)
        val receipt = h.ingress.submit(h.reference, BRIEF).copy(received = AssistantReceiveResult.filtered)
        rejects<IllegalArgumentException> { AssistantSubmission(receipt, true) }
    }

    @Test fun emptyCatalogHasNoToolsAndAmbiguousBindingsAreRejected(): Unit = fixture().use { h ->
        assertTrue(AssistantTools(h.reference, emptyList(), h.host).tools.isEmpty())
        rejects<IllegalArgumentException> { AssistantTools(h.reference, h.choices + h.choices, h.host) }
        rejects<IllegalArgumentException> { AssistantTools(h.reference, h.choices + h.choices.single().copy(project = "alias"), h.host) }
    }
    @Test fun resultPagesRetainUtf16FragmentsAndLongValuesThroughUtf8(): Unit = fixture().use { h ->
        val receipt = h.ingress.submit(h.reference, UNICODE_BRIEF)
        val source = h.store.triggers.get(receipt.triggerId)!!.text
        val index = source.indexOf("🔬")
        val host = object : AssistantToolsHost {
            override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                                attachments: List<com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment>) = h.host.submit(workspace, reference, brief, attachments)
            override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject {
                require(workspace == h.choices.single().workspace)
                return JSONObject().put("first", source.substring(index, index + 1)).put("second", source.substring(index + 1, index + 2)).put("number", Long.MAX_VALUE)
            }
        }
        val read = AssistantTools(h.reference, h.choices, host).tools.single { it.spec.name == AssistantTools.READ_RESULT }
        val result = JSONObject(String(read.execute(ARGS).toByteArray(Charsets.UTF_8), Charsets.UTF_8)).getJSONObject("result")
        assertEquals("🔬", result.getString("first") + result.getString("second")); assertEquals(Long.MAX_VALUE, result.getLong("number"))
    }

    /** docs/plugin/harness/assistant-live-conversation.md: the assistant asks, reads and hands over, and never writes. */
    @Test fun theAssistantDeclaresExactlyTheFiveConversationToolsIncludingAskWorkspace() = fixture().use { h ->
        assertEquals(listOf("send_request", "read_result", "ask_workspace", "search_cards", "read_card"),
            h.adapter.tools.map { it.spec.name })
        val ask = h.adapter.tools.single { it.spec.name == AssistantTools.ASK_WORKSPACE }
        assertEquals(listOf("project", "question"), ask.spec.parameters.map { it.name })
        assertTrue(ask.spec.description, ask.spec.description.contains("starts no work"))
    }

    /** The list ToolRegistry consults must be what the assistant actually declares. */
    @Test fun declaredConversationToolNamesMatchTheProtocolList() = fixture().use { h ->
        assertEquals(
            "Register the tool in ConversationToolProtocol so ToolRegistry does not replace its declared arguments with a summary parameter.",
            com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol.names,
            h.adapter.tools.map { it.spec.name }.toSet())
    }

    private fun fixture() = Fixture(directory.newFolder())
    private fun trace(name: String, vararg edges: Pair<String, String>, proof: JSONObject) {
        System.getProperty("assistantToolsEvidence")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "$name.json").writeText(JSONObject().put("scenario", name).put("trace", JSONArray(
                edges.map { (event, state) -> JSONObject().put("event", event).put("state", state).put("proof", proof) }
            )).toString(2))
        }
    }
    private inline fun <reified T : Throwable> rejects(action: () -> Unit): T {
        try { action() } catch (failure: Throwable) {
            if (failure is T) return failure
            throw AssertionError("Expected " + T::class.java.name + ", got " + failure, failure)
        }
        throw AssertionError("Expected " + T::class.java.name)
    }

    private class Fixture(root: File) : AutoCloseable {
        val store = Store(JdbcSqliteDatabase(File(root, "superagent.sqlite")))
        private val messages = JdbcSqliteDatabase(File(root, "source.sqlite"))
        val cards = CardRepository(PersonalStore(JdbcLedger(File(root, "cards.sqlite"))), File(root, "cards-cache"))
        val cardTools: List<ChatTool>
        val reference = AssistantMessageRef("library-a", "assistant-main", "original-message-id")
        private val workspace = AssistantWorkspaceRef("research", "binding-1")
        val choices = listOf(AssistantWorkspaceChoice("实验室", workspace))
        var allowed = true
        var listened = true
        var notifications = false
        var submitCalls = 0
        var readCalls = 0
        var completedReads = 0
        var submittedReference: AssistantMessageRef? = null
        var lastQuery: String? = null
        init {
            messages.transaction { db ->
                db.execute("CREATE TABLE message(id TEXT PRIMARY KEY,body TEXT,actor TEXT,at INTEGER)")
                db.execute("INSERT INTO message VALUES(?,?,?,?)", reference.messageId, ORIGINAL, "persisted-owner", 1_796_083_200_000L)
            }
            cards.create(AUTHORIZED_CARD, AUTHORIZED_BODY, "调研结论")
            cards.create(PRIVATE_CARD, PRIVATE_BODY, "私密资料")
            cardTools = CardReadTools({ cards }, mayRead = { it != PRIVATE_CARD }).tools()
        }
        private val engine = Engine(EngineOptions(store, policy = { object : Policy {
            override val version = "test"
            override val paused = false
            override val evalTimeoutMs = 60_000L
            override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>) = GateResult(true, "explicit")
            override fun revalidate(mandate: Mandate) = true
            override fun admitsInferred(rules: List<String>) = false
        } }, scope = SourceScope { _, _ -> ScopeResult(listened, reason = "source-disabled") },
            assessor = object : Assessor { override fun request(candidate: Candidate) { error("Tools must not evaluate inline") } },
            executor = object : Executor {
                override fun start(ticket: Ticket, assignment: Assignment) { error("Tools must not create a worker") }
                override fun deliver(ticket: Ticket, assignment: Assignment) { error("Unexpected worker delivery") }
                override fun stop(ticket: Ticket, assignment: Assignment, reason: String) { error("Unexpected stop") }
            }, outbox = object : Outbox {
                override fun send(message: OutboundMessage) { error("Unexpected outbound message") }
                override fun status(id: String): String? = null
                override fun withdraw(id: String) { error("Unexpected withdraw") }
            }, now = { "2026-12-01T00:00:00.000Z" }))
        private fun checkAccess(selected: AssistantWorkspaceRef) {
            if (!allowed || selected != workspace) throw SecurityException("Current workspace grant refused")
        }
        val ingress = AssistantIngress(workspace, object : AssistantIngressHost {
            override fun <T> withAuthorizedMessage(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                                                   accept: (PersistedAssistantMessage) -> T): T {
                checkAccess(workspace)
                if (reference != this@Fixture.reference) throw SecurityException("Wrong original identity")
                return messages.withSession { db ->
                    val saved = db.query("SELECT body,actor,at FROM message WHERE id=?", reference.messageId).single()
                    accept(PersistedAssistantMessage(reference, AssistantMessageRole.USER, saved.text(1), saved.long(2), saved.text(0)))
                }
            }
        }, engine)
        val host = object : AssistantToolsHost {
            override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                                attachments: List<com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment>): AssistantSubmission {
                submitCalls++
                checkAccess(workspace)
                submittedReference = reference
                val receipt = ingress.submit(reference, brief)
                return AssistantSubmission(receipt, notifications && receipt.received != AssistantReceiveResult.filtered)
            }
            override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject {
                readCalls++
                checkAccess(workspace)
                lastQuery = query
                val selection = reference?.resource?.removePrefix("trigger/") ?: query
                val rows = if (selection == null) store.read.recentTriggers() else listOfNotNull(store.triggers.get(selection))
                val result = JSONObject().put("triggers", JSONArray(rows.map { it.toJson() }))
                    .put("tickets", JSONArray(store.tickets.list().map { it.toJson() }))
                completedReads++
                return result
            }
        }
        val adapter = AssistantTools(reference, choices, host, cardTools)
        val send: ChatTool get() = adapter.tools[0]
        val read: ChatTool get() = adapter.tools[1]
        override fun close() { messages.close(); store.close() }
    }

    private companion object {
        const val ORIGINAL = "  比较论文 A 和 B。\n保留用户原文 🔬  "
        const val BRIEF = "把实验室的调研资料整理成一份完整报告，写明结论和引用来源。"
        const val UNICODE_BRIEF = "把实验室的调研资料🔬整理成一份完整报告，写明结论和引用来源。"
        const val ARGS = "{\"project\":\"实验室\"}"
        const val AUTHORIZED_CARD = "调研/Orca"
        const val AUTHORIZED_BODY = "Orca 的调研结论：工作流把任务、输入和输出连起来。"
        const val PRIVATE_CARD = "私密/隐藏"
        const val PRIVATE_BODY = "PRIVATE_CARD_BODY_MUST_NOT_LEAK"
    }
}
