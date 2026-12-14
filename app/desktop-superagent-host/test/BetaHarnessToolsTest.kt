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
        override fun declarations(): List<ToolSpec> = names.map { ToolSpec(it, "", emptyList()) }
        override fun prepare(calls: List<ToolCall>) { prepared += calls.map { it.name } }
        override fun presentation(call: ToolCall) = ToolPresentation("wrapped:" + call.name)
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
            executed += call.name
            return HarnessToolResult("wrapped", true)
        }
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

    @Test fun anInvalidSubmitReplyFailsForTheModelToCorrect() {
        val master = betaHarnessTools(session(SessionRole.orchestrator), RecordingTools(upstream))
        val missing = master.execute(ToolCall("reply", SubmitReplyTool.NAME, "{}"), "reply", "turn")
        assertFalse(missing.succeeded)
        assertTrue(missing.text.contains(SubmitReplyTool.NAME))
        val empty = master.execute(ToolCall("empty", SubmitReplyTool.NAME,
            JSONObject().put(StructuredReply.SUMMARY, " ").put(StructuredReply.SPOKEN, "口播").toString()), "empty", "turn")
        assertFalse(empty.succeeded)
        assertTrue(empty.text.contains(StructuredReply.SUMMARY))
    }
}
