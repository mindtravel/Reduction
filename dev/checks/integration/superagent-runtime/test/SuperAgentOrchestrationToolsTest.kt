package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.storage.QueryTelemetry
import com.mindtravel.reduction.runtime.api.storage.writeMetric
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AdmissionRow
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.EvalConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.ChannelLink
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceChannel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationPromptPreview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationScope
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationTools
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*

/** Actual Runtime/Engine/SQLite/queues/sessions. External resources, segmentation and management ports are explicit fixtures. */
class SuperAgentOrchestrationToolsTest {
    @get:org.junit.Rule val folder = TemporaryFolder()
    @Test fun toolsExposeThePinnedRoleCatalogAndRejectRoleOrSessionImpersonation() = fixture().use { h ->
        assertEquals(14, h.main.declarations().size)
        assertEquals(setOf("orchestrator_read", "orchestrator_route", "orchestrator_ticket_retry", "orchestrator_ticket_request_status", "orchestrator_ticket_note",
            "orchestrator_trigger_requeue", "orchestrator_eval", "orchestrator_eval_read", "orchestrator_eval_decide", "orchestrator_reply",
            "orchestrator_thread_unsubscribe", "orchestrator_settings_save", "orchestrator_policy_sync", "orchestrator_prompts_save"), h.main.declarations().map { it.name }.toSet())
        val worker = h.worker(h.accept("one"))
        assertEquals(setOf("orchestrator_read", "orchestrator_ack", "orchestrator_thread_unrelated", "orchestrator_thread_follow", "orchestrator_trigger_handback", "orchestrator_report"), worker.declarations().map { it.name }.toSet())
        val forbidden = h.call(worker, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(h.acceptItem("one"))))
        assertFalse(forbidden.succeeded); assertEquals("permission", forbidden.errorCode)
        val forged = OrchestrationTools(h.runtime, h.mainInfo.copy(id = "pretend-main"), null, CancelSignal(), h.services)
        assertFalse(h.call(forged, "orchestrator_read", JSONObject().put("resource", "tickets")).succeeded)
        h.trace("roles", "OT02" to "Rejected", proof = JSONObject().put("error", forbidden.text).put("ticketCount", h.tickets().size))
    }
    @Test fun routeRunsMixedItemsIndependentlyAndCannotIgnoreAnAcceptedBatchMember() = fixture().use { h ->
        h.trigger("one", thread = "batch"); h.trigger("two", thread = "batch"); h.trigger("three", thread = "other")
        h.evaluate()
        val invalid = h.acceptItem("three").apply { remove("worktree_name") }
        val items = JSONArray().put(h.acceptItem("one")).put(invalid)
            .put(JSONObject().put("kind", "ignore").put("trigger_id", "two").put("reason", "No work"))
            .put(JSONObject().put("kind", "ignore").put("trigger_id", "three").put("reason", "Not needed"))
        val result = h.ok(h.main, "orchestrator_route", JSONObject().put("decisions", items)).getJSONArray("results")
        assertEquals("accept", result.getJSONObject(0).getString("decision"))
        assertTrue(result.getJSONObject(1).getString("refused").contains("worktree_name"))
        assertTrue(result.getJSONObject(2).getString("refused").contains("whose Decision took its batch"))
        assertEquals("ignore", result.getJSONObject(3).getString("decision"))
        assertEquals(1, h.tickets().size)
        assertEquals(h.disposition("one").decisionId, h.disposition("two").decisionId)
        assertNotEquals(h.disposition("one").decisionId, h.disposition("three").decisionId)
        h.trace("route", "OT01" to "Running", "OT03" to "Routed", proof = JSONObject().put("results", result)
            .put("ticketCount", h.tickets().size).put("batch", JSONArray(h.tickets().single().origin.triggerIds)))
    }
    @Test fun routingReplayPreservesTitleAndAcknowledgementAndValidatesOnlyFieldsReadByItsKind() = fixture().use { h ->
        val ticket = h.accept("one")
        val retry = h.acceptItem("one").put("title", "Changed").put("acknowledgement", "Proceed")
        val result = h.ok(h.main, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(retry))).getJSONArray("results").getJSONObject(0)
        assertTrue(result.getString("reason").contains("title and acknowledgement unchanged"))
        assertEquals(ticket.title, h.ticket(ticket.id).title)
        assertEquals("Accepted", h.command { h.runtime.store.receipts.get(key("ack", "one"))!!.message.text })
        h.trigger("ignore"); h.evaluate()
        val ignore = JSONObject().put("kind", "ignore").put("trigger_id", "ignore").put("reason", "No work").put("title", "x".repeat(201)).put("worktree_name", "非法")
        assertEquals("ignore", h.ok(h.main, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(ignore))).getJSONArray("results").getJSONObject(0).getString("decision"))
    }
    @Test fun workerReadsOnlyItsActualResourcesAndMainReadsTheRealTicketSnapshot() = fixture().use { h ->
        val one = h.accept("one"); val two = h.accept("two"); val worker = h.worker(one)
        val data = h.ok(worker, "orchestrator_read", JSONObject().put("resource", "ticket/" + one.id))
        assertEquals(one.id, data.getString("id"))
        val calls = h.resourceCalls
        assertFalse(h.call(worker, "orchestrator_read", JSONObject().put("resource", "ticket/" + two.id)).succeeded)
        assertFalse(h.call(worker, "orchestrator_read", JSONObject().put("resource", "trigger/two")).succeeded)
        assertFalse(h.call(worker, "orchestrator_read", JSONObject().put("resource", "settings")).succeeded)
        assertEquals(calls, h.resourceCalls)
        assertEquals(2, h.ok(h.main, "orchestrator_read", JSONObject().put("resource", "tickets")).getJSONArray("items").length())
        h.trace("read", "OT01" to "Running", "OT06" to "Read", proof = JSONObject().put("ticket", data).put("resourceCalls", h.resourceCalls))
    }
    @Test fun aResourceReturningAfterAssignmentReplacementCannotLeakItsResult() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        val gate = CompletableFuture<Any?>(); h.resourceGate = gate
        val result = CompletableFuture.supplyAsync { h.call(worker, "orchestrator_read", JSONObject().put("resource", "ticket/" + ticket.id)) }
        assertTrue(h.readEntered.await(3, TimeUnit.SECONDS))
        h.replace(ticket.id)
        gate.complete(JSONObject().put("secret", "old result"))
        val refused = result.get(3, TimeUnit.SECONDS)
        assertFalse(refused.succeeded); assertFalse(refused.text.contains("old result"))
        h.trace("read-replaced", "OT01" to "Running", "OT07" to "Rejected", proof = JSONObject().put("error", refused.text)
            .put("currentAssignment", latestAssignment(h.ticket(ticket.id))!!.id).put("oldAssignment", latestAssignment(ticket)!!.id))
    }
    @Test fun progressAndAttentionPreserveTheOriginalUndefinedNullAndRelaySemantics() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        val plain = h.ok(worker, "orchestrator_report", report("progress", "Working"))
        assertEquals("internal_only", plain.getString("notification")); assertEquals(0, h.relays())
        val asked = h.ok(worker, "orchestrator_report", report("progress", "Need a choice").put("human_action", "Which dataset?"))
        assertEquals("orchestrator", asked.getString("notification")); assertEquals("Which dataset?", h.ticket(ticket.id).attention!!.question)
        val id = h.ticket(ticket.id).attention!!.id
        assertEquals(1, h.relays())
        h.ok(worker, "orchestrator_report", report("progress", "Still working"))
        assertEquals(id, h.ticket(ticket.id).attention!!.id)
        h.ok(worker, "orchestrator_report", report("progress", "Choice resolved").put("human_action", JSONObject.NULL))
        assertNull(h.ticket(ticket.id).attention)
        assertEquals("Choice resolved", latestReport(h.ticket(ticket.id))!!.summary)
        h.trace("report", "OT01" to "Running", "OT04" to "Reported", proof = JSONObject().put("reported", asked)
            .put("relays", h.relays()).put("ticket", h.ticket(ticket.id).toJson()))
    }
    /** A failed report may auto-retry once; the ready report of the replacement assignment must still reach the orchestrator. */
    @Test fun anEarlierAutoRetryDoesNotSwallowTheReplacementAssignmentsReadyRelay() = fixture().use { h ->
        val ticket = h.acceptHandoff("one")
        val first = h.worker(ticket)
        val failed = h.ok(first, "orchestrator_report", report("failed", "Worker hit a defect"))
        assertEquals("internal_only", failed.getString("notification")); assertEquals(0, h.relays())
        val replaced = h.ticket(ticket.id)
        assertEquals("autoRetry", replaced.assignments.first { it.id == latestAssignment(ticket)!!.id }.endedReason)
        val replacement = h.worker(replaced)
        val ready = h.ok(replacement, "orchestrator_report", report("ready", "Result ready"))
        assertEquals("orchestrator", ready.getString("notification")); assertEquals(1, h.relays())
        assertEquals("completed", h.ticket(ticket.id).ended?.outcome)
        h.trace("autoRetry", "OT01" to "Running", "OT04" to "Reported", proof = JSONObject().put("ready", ready)
            .put("relays", h.relays()).put("ticket", h.ticket(ticket.id).toJson()))
    }
    @Test fun rejectedReportRollsBackTheActualPrClaimAndReportTogether() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        val before = h.ticket(ticket.id).toJson().toString()
        val result = h.call(worker, "orchestrator_report", report("ready", "Ready").put("human_action", "Choose first").put("pr_number", 7))
        assertFalse(result.succeeded); assertEquals("questionWithResult", result.errorCode)
        assertEquals(before, h.ticket(ticket.id).toJson().toString())
        assertNull(h.command { h.runtime.store.get("claimed-pull") }); assertEquals(0, h.relays())
        h.trace("rollback", "OT01" to "Running", "OT05" to "Rejected", proof = JSONObject().put("error", result.text)
            .put("claim", JSONObject.NULL).put("relays", h.relays()).put("ticketUnchanged", before == h.ticket(ticket.id).toJson().toString()))
    }
    @Test fun aLatePrReadCannotReportOrClaimForTheReplacedAssignment() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        val gate = CompletableFuture<Any>(); h.pullGate = gate
        val result = CompletableFuture.supplyAsync { h.call(worker, "orchestrator_report", report("ready", "Late").put("pr_number", 7)) }
        assertTrue(h.pullEntered.await(3, TimeUnit.SECONDS)); h.replace(ticket.id)
        gate.complete(JSONObject().put("number", 7))
        val refused = result.get(3, TimeUnit.SECONDS)
        assertFalse(refused.succeeded); assertEquals("assignmentEnded", refused.errorCode)
        assertNull(h.command { h.runtime.store.get("claimed-pull") }); assertEquals(0, h.relays())
        assertEquals("blocked", latestReport(h.ticket(ticket.id))!!.state)
    }
    @Test fun acknowledgementsAndAttentionRepliesReturnTheActualOutboxStatus() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        val ack = h.ok(worker, "orchestrator_ack", JSONObject().put("trigger_id", "one").put("text", "Original ack"))
        assertTrue(ack.getBoolean("reused")); assertEquals("pending", ack.getString("acknowledgement"))
        h.ok(worker, "orchestrator_report", report("progress", "Need a choice").put("human_action", "Which dataset?"))
        val bad = h.call(h.main, "orchestrator_reply", JSONObject().put("purpose", "attention").put("ticket_id", ticket.id).put("human_action", "Wrong question").put("text", "Choose"))
        assertFalse(bad.succeeded)
        val reply = h.ok(h.main, "orchestrator_reply", JSONObject().put("purpose", "attention").put("ticket_id", ticket.id).put("human_action", "Which dataset?").put("text", "Choose"))
        assertEquals("pending", reply.getString("status"))
        assertEquals("pending", h.command { h.runtime.outbox.status(key("attention-reply", h.runtime.store.tickets.get(ticket.id)!!.attention!!.id)) })
        h.trace("reply", "OT01" to "Running", "OT08" to "Replied", proof = reply.put("ack", ack))
    }
    @Test fun readyReportCompletesThroughEngineAndProducesARealResultRelay() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        val terminal = h.call(worker, "orchestrator_report", report("ready", "Verified result"))
        assertTrue(terminal.text,terminal.succeeded)
        assertEquals("Verified result",terminal.completion)
        val result = JSONObject(terminal.text)
        assertEquals("orchestrator", result.getString("notification")); assertEquals("completed", h.ticket(ticket.id).ended!!.outcome)
        assertEquals(1, h.relays())
        val reply = h.ok(h.main, "orchestrator_reply", JSONObject().put("purpose", "result").put("ticket_id", ticket.id).put("text", "Verified result"))
        assertEquals("pending", reply.getString("status"))
        assertFalse(h.call(worker, "orchestrator_report", report("progress", "After completion")).succeeded)
    }
    @Test fun desktopResultsDefaultToOnePinnedReportAndHonorExplicitBriefs() = fixture().use { h ->
        h.acceptsDesktopReport = true
        val ticket = h.accept("full-result")
        val text = "First research finding.\n\nSecond research finding."
        assertTrue(h.call(h.worker(ticket),"orchestrator_report",report("ready",text)).succeeded)
        fun result(caption: String) = JSONObject().put("purpose","result").put("ticket_id",ticket.id).put("text",caption)
        h.ok(h.main,"orchestrator_reply",result("Part one"))
        h.ok(h.main,"orchestrator_reply",result("Part two").put("trigger_id",ticket.origin.triggerId))
        val pinned = h.command { h.runtime.store.receipts.waiting().map { it.message }.filter { it.kind == "reply" }.single() }
        val attachment = requireNotNull(h.command { h.runtime.deliveredReport(pinned) })
        assertEquals(text,attachment.getString("text"))
        assertTrue(attachment.getJSONObject("reference").getString("resource").startsWith("ticket/${ticket.id}/report/"))
        h.ok(h.main,"orchestrator_reply",result("Explicit human brief").put("full_report",false))
        val brief = h.command { h.runtime.store.receipts.waiting().map { it.message }.single { it.text == "Explicit human brief" } }
        assertNull(h.command { h.runtime.deliveredReport(brief) })
        assertTrue(h.command { h.runtime.isResultReply(brief) })
    }
    @Test fun explicitFullReportKeepsTheApprovedSpokenCaption() = fixture().use { h ->
        h.acceptsDesktopReport = true
        val ticket = h.accept("spoken-result")
        h.ok(h.worker(ticket),"orchestrator_report",report("ready","Full report body"))
        h.ok(h.main,"orchestrator_reply",JSONObject().put("purpose","result").put("ticket_id",ticket.id)
            .put("text","The upstream sources confirm the result.").put("full_report",true))
        val message = h.command { h.runtime.store.receipts.waiting().map { it.message }.single { it.kind == "reply" } }
        val attachment = requireNotNull(h.command { h.runtime.deliveredReport(message) })
        assertEquals("Full report body",attachment.getString("text"))
        assertEquals("The upstream sources confirm the result.",attachment.getString("caption"))
        assertTrue(attachment.getBoolean("captionProvided"))
    }
    @Test fun fallbackSpeechSkipsABoldHeadingWithItsInlineDate() = fixture().use { h ->
        h.acceptsDesktopReport = true
        val ticket = h.accept("source-finding")
        val finding = "所指项目为 GitHub 仓库 VirtusLab/orca，使用 Scala 定义开发流程。"
        val heading = "**Orca AI workflow 项目核查报告**（核查日期：2026-12-01，UTC）"
        val body = heading + "\n\n**一、项目身份**\n" + finding
        h.ok(h.worker(ticket),"orchestrator_report",report("ready",body))
        h.ok(h.main,"orchestrator_reply",JSONObject().put("purpose","result").put("ticket_id",ticket.id).put("text","Result"))
        val message = h.command { h.runtime.store.receipts.waiting().map { it.message }.single { it.kind == "reply" } }
        assertEquals(finding,h.command { h.runtime.deliveredReport(message) }!!.getString("caption"))
        assertFalse(h.runtime.isReportSummary(body,heading))
        assertTrue(h.runtime.isReportSummary(body,finding))
    }
    @Test fun settingsAndPromptPortsReceiveOrderedValuesAndPreviewDoesNotSave() = fixture().use { h ->
        val raw = "{\"block\":\"policy\",\"revision\":0,\"value\":{\"rules\":[],\"sources\":{\"z-last\":{\"allowed\":[]},\"a-first\":{\"allowed\":[]}}}}"
        val result = h.main.execute(ToolCall("save", "orchestrator_settings_save", raw), "save-op", "request")
        assertTrue(result.text, result.succeeded)
        assertEquals(listOf("z-last", "a-first"), h.savedSourceOrder)
        assertEquals(listOf("z-last", "a-first"), h.command { h.runtime.store.settings().policy.sources.keys.toList() })
        assertFalse(JSONObject(result.text).has("context_delivery"))
        val config = JSONObject().put("communication", "Team communication").put("scope", "Scope").put("delivery", "Delivery").put("skills", JSONObject())
        val preview = h.ok(h.main, "orchestrator_prompts_save", JSONObject().put("config", config).put("preview", true))
        assertEquals(2, preview.getJSONArray("previews").length()); assertEquals(2, h.previews.size); assertEquals(0, h.promptSaves)
        assertFalse(h.call(h.main, "orchestrator_prompts_save", JSONObject().put("config", config)).succeeded)
        h.trace("services", "OT01" to "Running", "OT09" to "Applied", proof = JSONObject().put("sourceOrder", JSONArray(h.savedSourceOrder))
            .put("saved", JSONObject(result.text)).put("previewCount", h.previews.size).put("promptSaves", h.promptSaves))
    }
    @Test fun mainNotesRetryAndWorkerThreadOperationsUseCoreCommands() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        h.ok(h.main, "orchestrator_ticket_note", JSONObject().put("ticket_id", ticket.id).put("text", "Use result"))
        assertTrue(h.ticket(ticket.id).inputs.any { it.text == "Use result" })
        val followed = h.ok(worker, "orchestrator_thread_follow", JSONObject().put("thread", "assistant:related").put("reason", "Related request"))
        assertTrue(followed.getBoolean("followed"))
        assertTrue(h.command { h.runtime.store.threads.get("assistant:related")!!.context.orEmpty().contains(ticket.id) })
        assertFalse(h.call(worker, "orchestrator_thread_unrelated", JSONObject().put("thread", "assistant:one").put("reason", "Own request")).succeeded)
        h.ok(worker, "orchestrator_report", report("blocked", "Need input"))
        val retried = h.ok(h.main, "orchestrator_ticket_retry", JSONObject().put("ticket_id", ticket.id))
        assertEquals("working/queued", retried.getJSONObject("ticket").getString("state"))
        assertNotEquals(latestAssignment(ticket)!!.id, latestAssignment(h.ticket(ticket.id))!!.id)
    }
    @Test fun proactiveEvalLoadsAndDecidesThroughTheActualAssessor() = fixture().use { h ->
        h.trigger("proactive", explicit = false); h.evaluate()
        val context = h.ok(h.main, "orchestrator_eval", JSONObject().put("trigger_id", "proactive"))
        assertTrue(context.length() > 0)
        val read = h.ok(h.main, "orchestrator_eval_read", JSONObject().put("trigger_id", "proactive").put("resource", "message"))
        assertTrue(read.toString().contains("Original proactive"))
        val decision = JSONObject().put("trigger_id", "proactive").put("decision", "ignore")
            .put("rule_assessments", JSONArray().put(JSONObject().put("rule_id", "fix").put("matched", false).put("reason", "Outside rule")))
            .put("direction", JSONObject().put("implementation_requested", false).put("target_basis", "undetermined").put("requires_design_decision", false).put("evidence", "Observation"))
            .put("title", "Observation").put("scope", "").put("reason", "No work")
        assertEquals("ignore", h.ok(h.main, "orchestrator_eval_decide", decision).getString("decision"))
        val saved = h.command { h.runtime.store.decisions.get(h.runtime.store.triggers.disposition("proactive")!!.decisionId!!)!! }
        assertEquals("ignore", saved.kind); assertTrue(h.tickets().isEmpty())
    }
    @Test fun nativePortsPreserveUpstreamSafeIntegerOffsetsAndPullNumbers() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        h.ok(h.main, "orchestrator_read", JSONObject().put("resource", "tickets").put("offset", 3_000_000_000L))
        assertEquals(3_000_000_000L, h.lastOffset)
        h.ok(worker, "orchestrator_report", report("progress", "PR checked").put("pr_number", 3_000_000_000L))
        assertEquals(3_000_000_000L, h.lastPull)
        val previous = latestReport(h.ticket(ticket.id))!!.summary
        assertFalse(h.call(worker, "orchestrator_report", report("progress", "Invalid number").put("pr_number", 9_007_199_254_740_992L)).succeeded)
        assertEquals(previous, latestReport(h.ticket(ticket.id))!!.summary)
    }
    @Test fun attachHandbackAndHumanStopRemainDistinctCoreOperations() = fixture().use { h ->
        val ticket = h.accept("one"); val worker = h.worker(ticket)
        h.trigger("extra"); h.evaluate()
        val attached = h.ok(h.main, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(
            JSONObject().put("kind", "attach").put("trigger_id", "extra").put("ticket_id", ticket.id).put("note", "Use result"))))
        assertEquals(ticket.id, attached.getJSONArray("results").getJSONObject(0).getJSONObject("ticket").getString("ticket_id"))
        assertTrue(h.ticket(ticket.id).inputs.any { it.triggerId == "extra" })
        assertFalse(h.call(h.main, "orchestrator_trigger_requeue", JSONObject().put("trigger_id", "extra")).succeeded)
        val returned = h.ok(worker, "orchestrator_trigger_handback", JSONObject().put("trigger_id", "extra").put("reason", "Different work"))
        assertTrue(returned.getBoolean("queued"))
        assertEquals(ticket.id, h.disposition("extra").handbacks!!.single().ticketId)
        h.trigger("stop", thread = "one")
        val stopped = h.ok(h.main, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(
            JSONObject().put("kind", "stop").put("trigger_id", "stop").put("ticket_id", ticket.id))))
        assertEquals("stop", stopped.getJSONArray("results").getJSONObject(0).getString("decision"))
        assertEquals("human", h.ticket(ticket.id).ended!!.by)
        assertEquals("stopped", h.ticket(ticket.id).ended!!.outcome)
    }
    @Test fun utf16ResourcePagesSurviveUtf8ToolTransportWithoutRoundingLongs() = fixture().use { h ->
        val original = "😀"
        val value = JSONObject().put("first", original.substring(0, 1)).put("second", original.substring(1))
            .put("whole", original).put("number", Long.MAX_VALUE)
        h.resourceGate = CompletableFuture.completedFuture<Any?>(value)
        val result = h.call(h.main, "orchestrator_read", JSONObject().put("resource", "tickets"))
        assertTrue(result.succeeded)
        assertTrue(result.text.contains("\\ud83d")); assertTrue(result.text.contains("\\ude00"))
        val transported = JSONObject(String(result.text.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertEquals(original, transported.getString("first") + transported.getString("second"))
        assertEquals(original, transported.getString("whole")); assertEquals(Long.MAX_VALUE, transported.getLong("number"))
    }

    @Test fun workerScopeUsesItsSessionTicketIdentityInsteadOfDecodingEndedTickets() {
        val telemetry = QueryTelemetry()
        fixture(telemetry).use { h ->
            val ticket = h.accept("one")
            val worker = h.worker(ticket)
            val info = SessionInfo(workerSessionId(ticket.id), ticket.execution!!.directory, ticket.title, SessionRole.worker)
            val assignment = latestAssignment(ticket)!!.id
            var added = 0
            val results = mutableListOf<JSONObject>()
            for (ended in listOf(100, 10000)) {
                h.command {
                    h.runtime.store.atomic {
                        while (added < ended) {
                            h.runtime.store.tickets.save(ticket.copy(id = "ended-$added", title = "Ended $added",
                                ended = com.mindtravel.reduction.plugin.harness.superagent.core.TicketEnd(
                                    "2026-12-01T00:00:01.000Z", "human", "stopped")))
                            added++
                        }
                    }
                }
                telemetry.reset()
                val started = System.nanoTime()
                assertTrue(worker.declarations().isNotEmpty())
                val elapsedNs = System.nanoTime() - started
                val ticketStatements = telemetry.matching("FROM ticket")
                val fullListRows = ticketStatements.filter { !it.sql.contains("WHERE id=?") }.filter { it.rows >= 0 }.sumOf { it.rows }
                val ticketRows = ticketStatements.filter { it.rows >= 0 }.sumOf { it.rows }
                val metric = JSONObject().put("ended", ended).put("elapsedNs", elapsedNs)
                    .put("ticketRows", ticketRows).put("fullListRows", fullListRows)
                    .put("statements", JSONArray(ticketStatements.map {
                        JSONObject().put("sql", it.sql).put("rows", it.rows)
                    }))
                writeMetric("item4-tools-scope-$ended", metric)
                results.add(metric)
            }
            assertEquals("scope must not decode ended tickets: $results", 0,
                results.sumOf { it.getInt("fullListRows") })
            assertEquals("only the current ticket lookup rows are read: $results",
                listOf(1, 1), results.map { it.getInt("ticketRows") })

            val cancelled = CancelSignal().also { it.cancel() }
            val cancelledTools = OrchestrationTools(h.runtime, info, assignment, cancelled, h.services)
            assertEquals("cancelled", h.call(cancelledTools, "orchestrator_read", JSONObject().put("resource", "tickets")).errorCode)
            val forgedInfo = info.copy(id = "worker-missing")
            h.runtime.sessions.ensure(forgedInfo).toCompletableFuture().get(5, TimeUnit.SECONDS)
            val forged = OrchestrationTools(h.runtime, forgedInfo, assignment, CancelSignal(), h.services)
            val forgedCall = h.call(forged, "orchestrator_read", JSONObject().put("resource", "tickets"))
            assertFalse(forgedCall.succeeded)
            assertEquals("permission", forgedCall.errorCode)
            val wrongDirectory = OrchestrationTools(h.runtime, info.copy(directory = File(h.root, "other").path), assignment, CancelSignal(), h.services)
            assertFalse(h.call(wrongDirectory, "orchestrator_read", JSONObject().put("resource", "tickets")).succeeded)
            h.authorized = false
            assertFalse(h.call(worker, "orchestrator_read", JSONObject().put("resource", "tickets")).succeeded)
            h.authorized = true
            h.command {
                val current = h.runtime.store.tickets.get(ticket.id)!!
                h.runtime.store.tickets.save(current.copy(assignments = mutableListOf(
                    current.assignments.single().copy(state = "ended", endedAt = "2026-12-01T00:00:01.000Z", endedReason = "done"))))
            }
            val endedTools = OrchestrationTools(h.runtime, info, assignment, CancelSignal(), h.services)
            val endedCall = h.call(endedTools, "orchestrator_read", JSONObject().put("resource", "tickets"))
            assertFalse(endedCall.succeeded)
            assertEquals("assignmentEnded", endedCall.errorCode)
        }
    }

    private fun fixture(telemetry: QueryTelemetry? = null) = Fixture(folder.newFolder(),
        telemetry?.let { t -> { db: SqliteDatabase -> t.wrap(db) } })
    private fun report(state: String, summary: String) = JSONObject().put("state", state).put("summary", summary)
    private class Fixture(val root: File, private val wrapDatabase: ((SqliteDatabase) -> SqliteDatabase)? = null) : WorkspaceRuntimeHost, AutoCloseable {
        private val workspace = AssistantWorkspaceRef("test", "binding")
        private val state = File(root, "runtime")
        val runtime: WorkspaceRuntime
        val mainInfo: SessionInfo
        val main: OrchestrationTools
        var authorized = true
        var resourceCalls = 0
        var lastOffset = 0L
        var lastPull = 0L
        var resourceGate: CompletableFuture<Any?>? = null
        var pullGate: CompletableFuture<Any>? = null
        val readEntered = CountDownLatch(1); val pullEntered = CountDownLatch(1)
        var savedSourceOrder = emptyList<String>()
        val previews = linkedMapOf<String, String>()
        var promptSaves = 0
        val services = object : OrchestrationServices {
            override val githubLogin = "fixture-owner"
            override fun checkSession(scope: OrchestrationScope) { check(authorized) { "Session grant revoked" } }
            override fun readResource(scope: OrchestrationScope, resource: String, offset: Long, limit: Int?, signal: CancelSignal): CompletionStage<Any?> {
                resourceCalls++; lastOffset = offset; readEntered.countDown(); resourceGate?.let { return it }
                return done(when { resource == "tickets" -> JSONObject().put("items", JSONArray(runtime.store.tickets.list().let { rows ->
                    if (offset >= rows.size) emptyList() else rows.drop(offset.toInt()).take(limit ?: 20).map(::ticketCard) }))
                    resource.startsWith("ticket/") -> runtime.store.tickets.get(resource.substringAfter("ticket/"))!!.toJson()
                    else -> error("No external resource fixture") })
            }
            override fun pauseSettings(scope: OrchestrationScope, paused: Boolean): CompletionStage<JSONObject> {
                runtime.store.saveSettings(runtime.store.settings().copy(paused = paused)); return done(JSONObject().put("paused", runtime.store.settings().paused))
            }
            override fun saveSettings(scope: OrchestrationScope, block: String, value: Any?, revision: Long, signal: CancelSignal): CompletionStage<JSONObject> {
                checkSession(scope); check(block == "policy" && revision == 0L)
                val input = value as Map<*, *>; savedSourceOrder = (input["sources"] as Map<*, *>).keys.map { it as String }
                runtime.store.saveSettings(SuperAgentSettings.fromValue(runtime.store.settings().toValue() + mapOf("policy" to value)))
                return done(JSONObject().put("revision", runtime.store.get("settings-revision")).put("context_delivery", "internal"))
            }
            override fun syncPolicy(scope: OrchestrationScope, source: String, signal: CancelSignal): CompletionStage<List<AllowedSender>> = error("No external sync fixture")
            override fun previewPrompts(scope: OrchestrationScope, config: NativeData) = OrchestrationPromptPreview("fixture", config["communication"] as String, config["scope"] as String)
            override fun cachePromptPreview(scope: OrchestrationScope, resource: String, text: String) { previews[scope.session.id + ":" + resource] = text }
            override fun savePrompts(scope: OrchestrationScope, config: NativeData, baseRevision: Long, signal: CancelSignal): CompletionStage<JSONObject> { promptSaves++; error("No external save fixture") }
            override fun readPull(scope: OrchestrationScope, number: Long, signal: CancelSignal): CompletionStage<Any> { lastPull = number; pullEntered.countDown(); return pullGate ?: done(JSONObject().put("number", number)) }
            override fun claimPull(scope: OrchestrationScope, ticketId: String, pull: Any): String? { runtime.store.set("claimed-pull", pull); return null }
            override fun warn(message: String) { runtime.store.set("last-tool-warning", message) }
        }
        init {
            val settings = SuperAgentSettings(policy = PolicyConfig(rules = listOf(Rule("fix", "Fix", true, "Fix explicit defects")), sources = mapOf(
                "assistant" to SourcePolicy(allowed = listOf(AllowedSender("person")), admission = mapOf("default" to AdmissionRow(listedUnaddressed = "inferred"))))), eval = EvalConfig(mode = "auto"))
            runtime = WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace, state, settings), this)
            runtime.ready.get(5, TimeUnit.SECONDS)
            mainInfo = SessionInfo(runtime.masterId, state.canonicalPath, "Main", SessionRole.orchestrator)
            runtime.sessions.ensure(mainInfo).toCompletableFuture().get(5, TimeUnit.SECONDS)
            main = OrchestrationTools(runtime, mainInfo, null, CancelSignal(), services)
        }
        fun <T> command(action: () -> T): T = runtime.command(action).get(5, TimeUnit.SECONDS)
        fun tickets() = command { runtime.store.tickets.list() }
        fun ticket(id: String) = command { runtime.store.tickets.get(id)!! }
        fun disposition(id: String) = command { runtime.store.triggers.disposition(id)!! }
        fun relays() = command { runtime.store.readSql { it.query("SELECT COUNT(*) FROM effect WHERE kind='relay'").single().long(0).toInt() } }
        fun trigger(id: String, thread: String = id, explicit: Boolean = true, meta: Map<String, String> = emptyMap()) {
            runtime.receive(Trigger(id, "assistant", listOf(ThreadRef("assistant", thread)), ActorRef("assistant", "person"), true,
                "2026-12-01T00:00:00.000Z", "Original " + id, meta, addressed = if (explicit) "direct" else null,
                channel = ChannelRef("assistant", thread, mapOf("message" to id)))).get(5, TimeUnit.SECONDS)
        }
        fun acceptHandoff(id: String): Ticket {
            trigger(id, meta = mapOf("workspaceId" to "workspace", "workspaceBinding" to "binding")); evaluate()
            val result = ok(main, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(acceptItem(id)))).getJSONArray("results").getJSONObject(0)
            return ticket(result.getJSONObject("ticket").getString("ticket_id"))
        }
        fun evaluate() = command { runtime.engine.evaluateDue() }
        fun acceptItem(id: String) = JSONObject().put("kind", "accept").put("trigger_id", id).put("title", "Work " + id).put("worktree_name", "work-" + id).put("acknowledgement", "Accepted")
        fun accept(id: String): Ticket {
            trigger(id); evaluate()
            val result = ok(main, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(acceptItem(id)))).getJSONArray("results").getJSONObject(0)
            return ticket(result.getJSONObject("ticket").getString("ticket_id"))
        }
        fun worker(ticket: Ticket): OrchestrationTools {
            val info = SessionInfo(workerSessionId(ticket.id), ticket.execution!!.directory, ticket.title, SessionRole.worker)
            runtime.sessions.ensure(info).toCompletableFuture().get(5, TimeUnit.SECONDS)
            val assignment = latestAssignment(ticket)!!.id
            command { runtime.engine.assignmentStarted(ticket.id, assignment) }
            return OrchestrationTools(runtime, info, assignment, CancelSignal(), services)
        }
        fun replace(id: String) = command { runtime.engine.report(id, WorkerReport("blocked", "Need input")); runtime.engine.retryTicket(id) }
        fun call(tools: OrchestrationTools, name: String, args: JSONObject) = tools.execute(ToolCall("call", name, args.toString()), "execution", "request")
        fun ok(tools: OrchestrationTools, name: String, args: JSONObject): JSONObject {
            val result = call(tools, name, args); assertTrue(name + ": " + result.text, result.succeeded); return JSONObject(result.text)
        }
        fun trace(name: String, vararg edges: Pair<String, String>, proof: JSONObject) {
            System.getProperty("orchestrationToolsEvidence")?.let { out -> File(out).mkdirs(); File(out, name + ".json").writeText(
                JSONObject().put("scenario", name).put("trace", JSONArray(edges.map { (event, state) -> JSONObject().put("event", event).put("state", state).put("proof", proof) })).toString(2)) }
        }
        override fun openDatabase(file: File) = JdbcSqliteDatabase(file).let { db -> wrapDatabase?.invoke(db) ?: db }
        override fun configured() = false // Explicit test driving keeps automatic pumps from consuming the observations.
        override fun checkWorkspace(workspace: AssistantWorkspaceRef) { require(workspace == this.workspace) }
        override fun modelHost(runtime: WorkspaceRuntime) = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession = error("This fixture drives real tools without an external model")
            override fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools = error("No external inference")
            override fun systemPrompt(info: SessionInfo) = "Fixture"
            override fun checkActive(info: SessionInfo) { check(authorized) }
        }
        var acceptsDesktopReport = false
        override fun sourceKinds(runtime: WorkspaceRuntime) = listOf(SourceKind("assistant", Localized("对话", "Chat"), Localized("", ""), { it },
            scope = { _, _ -> ScopeResult(true, observed = true) }, channel = object : SourceChannel {
                override fun supportsFullReport(channel: ChannelRef) = acceptsDesktopReport
                override fun send(message: OutboundMessage): CompletionStage<SendResult> = error("Configured-false fixture must retain pending outbox receipts")
                override fun link(address: Map<String, String>, links: Map<String, String>) = ChannelLink("", Localized("对话", "Chat"))
            }))
        override fun directories(runtime: WorkspaceRuntime) = object : WorkspaceDirectories {
            override fun exists(directory: String) = done(false)
            override fun prepare(directory: String, command: String, environment: Map<String, String>, signal: CancelSignal, timeoutMs: Long): CompletionStage<Unit> = error("No automatic launch in this fixture")
        }
        override fun background(runtime: WorkspaceRuntime) = NativeWorkerBackground(runtime.sessions, null, null, runtime.control)
        override fun environment(ticket: Ticket) = emptyMap<String, String>()
        override fun sourceLink(trigger: Trigger) = done(emptyMap<String, String>())
        override fun readRepository(path: String, directory: Boolean, signal: CancelSignal): CompletionStage<String> = error("No external repository fixture")
            override fun terminalMessages(ticket: Ticket, request: String) = emptyList<OutboundMessage>()
        override fun observe(type: String, data: JSONObject) {}
        override fun close() { runtime.close() }
        companion object { fun <T> done(value: T): CompletionStage<T> = CompletableFuture.completedFuture(value) }
    }
}
