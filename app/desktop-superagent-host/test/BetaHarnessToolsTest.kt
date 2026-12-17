package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shelf adds the main session's reply tool; the harness group decides which wrapped tools exist. */
class BetaHarnessToolsTest {
    private val upstream = listOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note", "search_cards", "read_card")

    private class RecordingTools(private val names: List<String>) : HarnessTools {
        val executed = mutableListOf<String>()
        val prepared = mutableListOf<String>()
        val prepareBatches = mutableListOf<List<String>>()
        var prepareCalls = 0
        override fun declarations(): List<ToolSpec> = names.map { ToolSpec(it, "", emptyList()) }
        override fun prepare(calls: List<ToolCall>) {
            prepareCalls++
            prepareBatches += calls.map { it.name }
            prepared += calls.map { it.name }
        }
        override fun presentation(call: ToolCall) = ToolPresentation("wrapped:" + call.name)
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
            executed += call.name
            return HarnessToolResult("wrapped", true)
        }
    }

    private class GuardedTools(private val names: List<String>) : HarnessTools, ToolBatchGuard {
        var checks = 0
        var fail = false
        var prepareCalls = 0
        override fun declarations(): List<ToolSpec> = names.map { ToolSpec(it, "", emptyList()) }
        override fun checkBatch() {
            checks++
            if (fail) throw IllegalStateException("assignment ended")
        }
        override fun prepare(calls: List<ToolCall>) { prepareCalls++ }
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult =
            error("wrapped execute must not be used for submit_reply")
    }

    private fun session(role: SessionRole) = SessionInfo("session", "/tmp/session", "title", role)

    @Test fun theShelfAddsOnlyTheReplyToTheWrappedDeclaration() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        assertNotSame(wrapped, master)
        assertEquals(ToolRequirement.REQUIRED,master.delivery.requirement)
        assertEquals(upstream + SubmitReplyTool.NAME, master.declarations().map { it.name })
        assertEquals(1, master.declarations().count { it.name == SubmitReplyTool.NAME })
    }

    @Test fun aWorkerKeepsTheUndecoratedList() {
        val wrapped = RecordingTools(upstream)
        val worker = betaHarnessTools(session(SessionRole.worker), wrapped)
        assertSame(wrapped, worker)
        assertEquals(ToolRequirement.AUTO,worker.delivery.requirement)
        assertEquals(upstream, worker.declarations().map { it.name })
    }

    @Test fun prepareDelegatesEveryWrappedCallExceptTheReply() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        master.prepare(listOf(ToolCall("one", "orchestrator_read", "{}"), ToolCall("two", SubmitReplyTool.NAME, "{}")))
        assertEquals(listOf("orchestrator_read"), wrapped.prepared)
        assertEquals(listOf(listOf("orchestrator_read")), wrapped.prepareBatches)
    }

    @Test fun prepareSkipsDownstreamWhenOnlyReplyRemainsButStillChecksTheSession() {
        val wrapped = GuardedTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        master.prepare(listOf(ToolCall("reply", SubmitReplyTool.NAME, "{}")))
        assertEquals(0, wrapped.prepareCalls)
        assertEquals(1, wrapped.checks)
    }

    @Test fun mixedBatchDelegatesRemainingCallsOnceInOriginalOrder() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        master.prepare(listOf(
            ToolCall("r1", "read_card", "{}"),
            ToolCall("reply", SubmitReplyTool.NAME, "{}"),
            ToolCall("r2", "orchestrator_read", "{}"),
            ToolCall("reply2", SubmitReplyTool.NAME, "{}"),
        ))
        assertEquals(1, wrapped.prepareCalls)
        assertEquals(listOf(listOf("read_card", "orchestrator_read")), wrapped.prepareBatches)
    }

    @Test fun replyExecutionChecksTheSessionBeforeSubmitting() {
        val wrapped = GuardedTools(upstream).apply { fail = true }
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        val arguments = JSONObject().put(StructuredReply.SUMMARY, "结论已确认。")
            .put(StructuredReply.SPOKEN, "结论已确认。").toString()
        val failure = runCatching {
            master.execute(ToolCall("reply", SubmitReplyTool.NAME, arguments), "reply", "turn")
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(1, wrapped.checks)
    }

    @Test fun theFunctionReferenceTheHostUsesStillAddsTheReplyTool() {
        val wrap: (SessionInfo, HarnessTools) -> HarnessTools = ::betaHarnessTools
        val master = wrap(session(SessionRole.orchestrator), RecordingTools(upstream))
        assertTrue(master.declarations().any { it.name == SubmitReplyTool.NAME })
    }

    @Test fun submitReplyBelongsToTheMainGroupRatherThanBeingUnconditional() {
        val wrapped = RecordingTools(upstream)
        val withoutGroup = betaHarnessTools(session(SessionRole.orchestrator), wrapped,
            TicketGrant(groups = setOf("card.read")))
        assertEquals(ToolRequirement.AUTO,withoutGroup.delivery.requirement)
        assertFalse(withoutGroup.declarations().any { it.name == SubmitReplyTool.NAME })
        val denied = withoutGroup.execute(
            ToolCall("reply", SubmitReplyTool.NAME, """{"summary":"x","spoken":"x"}"""), "reply", "turn")
        assertFalse(denied.succeeded)
        assertEquals("denied", denied.errorCode)
        assertEquals(emptyList<String>(), wrapped.executed)
    }

    @Test fun theMainGroupAddsTheReplyAndDelegatesTheRest() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped,
            TicketGrant(groups = TicketGrant.READ_ONLY_GROUPS))
        assertTrue(master.declarations().any { it.name == SubmitReplyTool.NAME })
        assertEquals("wrapped", master.execute(ToolCall("read", "orchestrator_read", "{}"), "read", "turn").text)
        assertEquals(listOf("orchestrator_read"), wrapped.executed)
    }

    @Test fun aValidSubmitReplyCompletesTheTurn() {
        val master = betaHarnessTools(session(SessionRole.orchestrator), RecordingTools(upstream))
        val arguments = JSONObject().put(StructuredReply.SUMMARY, "结论已确认。")
            .put(StructuredReply.SPOKEN, "结论已确认。").put(StructuredReply.FULL, "完整正文。").toString()
        val result = master.execute(ToolCall("reply", SubmitReplyTool.NAME, arguments), "reply", "turn")
        assertTrue(result.succeeded)
        assertEquals(ModelText.text("tool/submit_reply/success"), result.text)
        assertEquals(StructuredReply("结论已确认。", "结论已确认。", "完整正文。"), StructuredReply.parse(result.completion.orEmpty()))
    }

    @Test fun documentedPreparationPathsCoverSkippedMixedSubmittedAndRefusedBatches() {
        val traces = org.json.JSONArray()
        val replyArgs = JSONObject().put(StructuredReply.SUMMARY, "结论已确认。")
            .put(StructuredReply.SPOKEN, "结论已确认。").toString()
        val only = GuardedTools(upstream)
        val masterOnly = betaHarnessTools(session(SessionRole.orchestrator), only)
        masterOnly.prepare(listOf(ToolCall("reply", SubmitReplyTool.NAME, "{}")))
        assertTrue(masterOnly.execute(ToolCall("reply", SubmitReplyTool.NAME, replyArgs), "reply", "turn").succeeded)
        traces.put(org.json.JSONArray()
            .put(JSONObject().put("event", "TP01").put("state", "ReplyOnly"))
            .put(JSONObject().put("event", "TP03").put("state", "Submitted")))

        val refused = GuardedTools(upstream)
        val masterRefused = betaHarnessTools(session(SessionRole.orchestrator), refused)
        masterRefused.prepare(listOf(ToolCall("reply", SubmitReplyTool.NAME, "{}")))
        refused.fail = true
        assertTrue(runCatching {
            masterRefused.execute(ToolCall("reply", SubmitReplyTool.NAME, replyArgs), "reply", "turn")
        }.isFailure)
        traces.put(org.json.JSONArray()
            .put(JSONObject().put("event", "TP01").put("state", "ReplyOnly"))
            .put(JSONObject().put("event", "TP04").put("state", "Refused")))

        val mixed = RecordingTools(upstream)
        val masterMixed = betaHarnessTools(session(SessionRole.orchestrator), mixed)
        masterMixed.prepare(listOf(
            ToolCall("r1", "read_card", "{}"),
            ToolCall("reply", SubmitReplyTool.NAME, "{}"),
            ToolCall("r2", "orchestrator_read", "{}"),
        ))
        assertTrue(masterMixed.execute(ToolCall("r1", "read_card", "{}"), "r1", "turn").succeeded)
        traces.put(org.json.JSONArray()
            .put(JSONObject().put("event", "TP02").put("state", "Downstream"))
            .put(JSONObject().put("event", "TP05").put("state", "Done")))
        java.io.File("build/tool-preparation.json").apply {
            parentFile.mkdirs()
            writeText(JSONObject().put("traces", traces).toString())
        }
    }

    @Test fun anInvalidSubmitReplyFailsForTheModelToCorrect() {
        val master = betaHarnessTools(session(SessionRole.orchestrator), RecordingTools(upstream))
        val missing = master.execute(ToolCall("reply", SubmitReplyTool.NAME, "{}"), "reply", "turn")
        assertFalse(missing.succeeded)
        assertTrue(missing.text, missing.text.startsWith(ModelText.text("runtime/tool/failure/prefix")))
        assertTrue(missing.text, missing.text.contains("没有执行"))
        assertTrue(missing.text.contains(SubmitReplyTool.NAME))
        val empty = master.execute(ToolCall("empty", SubmitReplyTool.NAME,
            JSONObject().put(StructuredReply.SUMMARY, " ").put(StructuredReply.SPOKEN, "口播").toString()), "empty", "turn")
        assertFalse(empty.succeeded)
        assertTrue(empty.text.contains(StructuredReply.SUMMARY))
    }
}
