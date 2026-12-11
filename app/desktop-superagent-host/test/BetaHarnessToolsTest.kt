package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.model.ToolCall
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

class BetaHarnessToolsTest {
    private val upstream = listOf(
        "orchestrator_route", "orchestrator_read", "orchestrator_ticket_note", "search_cards", "read_card",
        "orchestrator_reply", "orchestrator_eval", "orchestrator_ack", "orchestrator_settings_save",
        "orchestrator_policy_sync", "orchestrator_prompts_save", "orchestrator_ticket_retry",
        "orchestrator_thread_follow", "orchestrator_trigger_handback",
        "write_file", "shell", "job_output", "subagent", "todo")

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

    @Test fun theMasterSessionGetsExactlyTheSixDeclarations() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        assertNotSame(wrapped, master)
        assertEquals(
            setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
                "search_cards", "read_card", "submit_reply"),
            master.declarations().map { it.name }.toSet())
        assertEquals(6, master.declarations().size)
    }

    @Test fun theUnwrappedSessionStillHasTheUpstreamList() {
        val wrapped = RecordingTools(upstream)
        assertEquals(upstream, wrapped.declarations().map { it.name })
    }

    @Test fun aWorkerKeepsTheUndecoratedList() {
        val wrapped = RecordingTools(upstream)
        val worker = betaHarnessTools(session(SessionRole.worker), wrapped)
        assertSame(wrapped, worker)
        assertEquals(upstream, worker.declarations().map { it.name })
    }

    @Test fun theMasterSessionStillHasNoTodoTool() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        assertFalse(master.declarations().any { it.name == "todo" })
        assertEquals(6, master.declarations().size)
    }

    @Test fun aWorkerCallToTodoReachesTheWrappedTool() {
        val wrapped = RecordingTools(upstream)
        val worker = betaHarnessTools(session(SessionRole.worker), wrapped)
        val result = worker.execute(ToolCall("todo", "todo", """{"action":"list"}"""), "todo", "turn")
        assertTrue(result.succeeded)
        assertEquals(listOf("todo"), wrapped.executed)
    }

    @Test fun aMasterCallToTodoIsDeniedWithoutReachingTheWrappedTool() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        val result = master.execute(ToolCall("todo", "todo", """{"action":"add","text":"交周报"}"""), "todo", "turn")
        assertFalse(result.succeeded)
        assertEquals("unknown_tool", result.errorCode)
        assertEquals(emptyList<String>(), wrapped.executed)
    }

    @Test fun unknownNamesNeverReachTheWrappedTools() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        val result = master.execute(ToolCall("call", "shell", "{}"), "call", "turn")
        assertFalse(result.succeeded)
        assertEquals("denied", result.errorCode)
        assertEquals(emptyList<String>(), wrapped.executed)
        master.execute(ToolCall("read", "orchestrator_read", "{}"), "read", "turn")
        assertEquals(listOf("orchestrator_read"), wrapped.executed)
    }

    @Test fun prepareDelegatesOnlyKeptToolCalls() {
        val wrapped = RecordingTools(upstream)
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped)
        master.prepare(listOf(ToolCall("one", "orchestrator_read", "{}"), ToolCall("two", "shell", "{}")))
        assertEquals(listOf("orchestrator_read"), wrapped.prepared)
    }

    @Test fun theFunctionReferenceTheHostUsesStillAddsTheReplyTool() {
        val wrap: (SessionInfo, HarnessTools) -> HarnessTools = ::betaHarnessTools
        val master = wrap(session(SessionRole.orchestrator), RecordingTools(upstream))
        assertTrue(master.declarations().any { it.name == SubmitReplyTool.NAME })
    }

    @Test fun aWriteToolIsNotInTheMainSessionGrantAndIsDeniedNotMerelyFiltered() {
        val wrapped = RecordingTools(upstream)
        val main = TicketGrant.readOnly()
        assertFalse(main.permitsCapability("shell"))
        assertFalse(main.permitsCapability("write_file"))
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped, main)
        val result = master.execute(ToolCall("call", "shell", "{}"), "call", "turn")
        assertFalse(result.succeeded)
        assertEquals("denied", result.errorCode)
        assertEquals(emptyList<String>(), wrapped.executed)
    }

    @Test fun theShelfIsDerivedFromTheGrantItIsGiven() {
        val wrapped = RecordingTools(upstream)
        val narrow = TicketGrant(capabilities = setOf("read_card"))
        val master = betaHarnessTools(session(SessionRole.orchestrator), wrapped, narrow)
        assertEquals(setOf("read_card", "submit_reply"), master.declarations().map { it.name }.toSet())
        assertEquals("wrapped", master.execute(ToolCall("read", "read_card", "{}"), "read", "turn").text)
        val route = master.execute(ToolCall("route", "orchestrator_route", "{}"), "route", "turn")
        assertFalse(route.succeeded)
        assertEquals("denied", route.errorCode)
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
