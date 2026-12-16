package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticContractTest {
    @Test fun productionWorkspaceAndJobObservationsHaveFormalDefinitions() {
        val refs = JSONObject()
        val shellRefs = JSONObject().put("executionCallId", "call-1")
        val toolRefs = JSONObject().put("tool", "fixture").put("executionCallId", "call-1")
        val valid = mutableListOf<Pair<String, JSONObject>>()
        for (name in listOf("trigger.received", "trigger.followup", "eval.started", "trigger.requeued", "policy.changed",
            "decision.recorded", "assignment.started", "ticket.created", "ticket.autoRetried", "thread.unsubscribed",
            "ticket.resumed", "ticket.ended", "assignment.ended", "thread.subscribed"))
            valid += "workspace.$name" to JSONObject().put("at", "2026-12-15T00:00:00Z").put("data", JSONObject().put("ticketId", "task-1"))
        valid += "workspace.policy.sync_failed" to JSONObject().put("message", "source failed")
        valid += "workspace.tool.started" to JSONObject().put("executionId", "execution-1").put("requestId", "request-1").put("call", JSONObject())
        valid += "workspace.tool.completed" to JSONObject().put("executionId", "execution-1").put("callId", "call-1")
            .put("succeeded", true).put("result", "done")
        valid += "workspace.model.retry" to JSONObject().put("kind", "model_transport").put("provider", "deepseek")
            .put("attempt", 2).put("maximumAttempts", 3).put("since", "2026-12-15T00:00:00Z")
        valid += "workspace.tool.recovered" to JSONObject().put("executionId", "execution-1").put("call", JSONObject())
        valid += "workspace.tool.unconfirmed" to JSONObject().put("call", JSONObject())
        valid += "workspace.model.request" to JSONObject().put("requestId", "request-1").put("sources", JSONArray())
            .put("messages", 1).put("tools", JSONArray())
        valid += "workspace.correction" to JSONObject().put("used", 1).put("limit", 2).put("message", "retry").put("round", 1)
        valid += "workspace.model.completed_without_output" to JSONObject().put("round", 1)
        valid += "workspace.invalid_model_output" to JSONObject().put("kind", "INVALID_OUTPUT").put("message", "bad").put("round", 1)
        valid += "workspace.network_error" to JSONObject().put("attempt", 1).put("partial", "").put("round", 1)
        valid += "workspace.gateway_error" to JSONObject().put("attempt", 1).put("partial", "").put("round", 1)
        valid += "workspace.response" to JSONObject().put("content", "hello").put("calls", JSONArray()).put("round", 1)
        valid += "workspace.tool_result" to JSONObject().put("callId", "call-1").put("name", "shell").put("result", "ok").put("round", 1)
        valid += "workspace.awaiting_notification" to JSONObject().put("round", 1)
        valid += "workspace.host.failure" to JSONObject().put("ticketId", "task-1").put("code", "execution_environment_unavailable")
            .put("message", "failed").put("detail", "detail").put("at", "2026-12-15T00:00:00Z")
        valid += "workspace.workspace.command" to JSONObject().put("kind", "verify").put("directory", "/tmp/work").put("exitCode", 0)
            .put("cancelled", false).put("processTreeExited", true).put("supervisorPid", 7).put("observedPids", JSONArray().put(7))
        valid += "workspace.workspace.command.transport" to JSONObject().put("kind", "shell").put("argv", JSONArray().put("sh"))
            .put("cwd", "/tmp/work").put("launcherExit", 0).put("stdoutPrefix", "").put("stderrPrefix", "")
        valid += "workspace.lifecycle" to JSONObject().put("action", "close").put("state", "completed").put("masterSessionId", "orchestrator-1")
        valid += "card.save" to JSONObject().put("composing", false).put("rerendered", false)
            .put("baseRevision", "1".repeat(64)).put("resultRevision", "2".repeat(64))
            .put("lengthBefore", 40).put("lengthAfter", 12).put("explicitDelete", false)
        valid += "card.save.shrunk" to JSONObject().put("composing", false).put("rerendered", false)
            .put("baseRevision", "1".repeat(64)).put("resultRevision", "2".repeat(64))
            .put("lengthBefore", 40).put("lengthAfter", 12).put("explicitDelete", false)
        valid += "card.save.diverged" to JSONObject().put("screenLength", 40).put("savedLength", 12)
            .put("blockCount", 2).put("firstDifferentBlock", 1)
        valid += "card.open.diverged" to JSONObject().put("screenLength", 40).put("savedLength", 12)
            .put("blockCount", 2).put("firstDifferentBlock", 1)
        for ((type, data) in valid) {
            val issues = DiagnosticContract.validateEvent(type, data, refs, "")
            assertEquals("$type: $issues", 0, issues.length())
            assertTrue("$type should be registered", DiagnosticContract.catalog().toString().contains("\"$type\""))
        }
        val job = JSONObject().put("command", "echo ok")
        assertEquals(0, DiagnosticContract.validateEvent("shell.job.dispatched", job, shellRefs, "").length())
        val result = JSONObject().put("command", "echo ok").put("exit", JSONObject.NULL).put("succeeded", false).put("outputPrefix", "error")
        assertEquals(0, DiagnosticContract.validateEvent("shell.job.result", result, shellRefs, "").length())
        assertEquals(0, DiagnosticContract.validateEvent("shell.launch.rejected", JSONObject().put("exception", JSONArray()), shellRefs, "failed").length())
        assertEquals(0, DiagnosticContract.validateEvent("tool.aborted", JSONObject().put("exception", JSONArray()), toolRefs, "failed").length())
        assertEquals(0, DiagnosticContract.validateEvent("conversation.image.rejected",
            JSONObject().put("sessionId", "session-1").put("reason", "inbox_rejected"), refs, "incomplete").length())
    }

    @Test fun unregisteredEventsAndMissingOrInvalidFieldsStillReportIssues() {
        assertEquals("unknown_event", DiagnosticContract.validateEvent("workspace.unregistered", JSONObject(), JSONObject(), "")
            .getJSONObject(0).getString("code"))
        val missing = DiagnosticContract.validateEvent("workspace.lifecycle", JSONObject().put("action", "close"), JSONObject(), "")
        assertTrue((0 until missing.length()).any { missing.getJSONObject(it).getString("field") == "data.masterSessionId" })
        val invalid = DiagnosticContract.validateEvent("shell.job.result",
            JSONObject().put("command", "echo ok").put("exit", "soon").put("succeeded", true).put("outputPrefix", ""),
            JSONObject().put("executionCallId", "call-1"), "")
        assertTrue((0 until invalid.length()).any { invalid.getJSONObject(it).getString("field") == "data.exit" })
    }
}
