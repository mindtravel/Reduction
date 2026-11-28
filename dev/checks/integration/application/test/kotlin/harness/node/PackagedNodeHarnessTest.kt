package com.mindtravel.reduction.harness.node

import com.mindtravel.reduction.core.settings.CapabilityPackages
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ChatRequest
import com.mindtravel.reduction.model.chat.ChatStreamEvent
import com.mindtravel.reduction.model.chat.Role
import com.mindtravel.reduction.model.chat.ToolRoundBudget
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PackagedNodeHarnessTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun harness(steps: Int, result: String, budget: ToolRoundBudget): PackagedNodeHarness {
        val packages = CapabilityPackages(temporary.newFolder())
        val actions = JSONArray()
        repeat(steps) { actions.put(JSONObject().put("tool", "lookup").put("arguments", JSONObject())) }
        val manifest = JSONObject().put("id", "ext-node").put("apiVersion", 1).put("version", 1)
            .put("kind", "harness").put("name", "Node").put("description", "Node budget fixture")
            .put("provider", JSONObject().put("steps", actions).put("result", result))
        packages.install(manifest, false)
        packages.enable("ext-node", true)
        return PackagedNodeHarness(packages, checkNotNull(packages.active("harness")), budget)
    }

    private class Lookup : ChatTool {
        override val spec = ToolSpec("lookup", "Look up a fixture", emptyList())
        var calls = 0
        override fun execute(argumentsJson: String): String = "receipt-${++calls}"
    }

    @Test fun packageAndModelShareOneBudgetAndOneFinalReply() {
        val limit = ToolRoundBudget.WORKSPACE_LIMIT
        for (prefix in listOf(limit - 1, limit)) {
            val attempt = WorkspaceNodeAttempt()
            val runner = harness(prefix, "model", attempt.toolRounds)
            val lookup = Lookup()
            val tools = ToolRegistry(listOf(lookup))
            var toolRequests = 0
            var finalRequests = 0
            val result = runner.run(JSONObject().put("assignment", "Work"), tools, {}) { input ->
                assertEquals("receipt-$prefix", input.getString("harnessToolResult"))
                val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, input.toString())), tools.specs())
                attempt.runPage(request, tools, false, {}, { false }) { outgoing ->
                    if (outgoing.tools.isEmpty()) {
                        finalRequests++
                        assertTrue(outgoing.messages.any { it.role == Role.USER && it.content == input.toString() })
                        val receipts = outgoing.messages.filter { it.role == Role.TOOL }.map { it.content }
                        assertEquals(if (prefix == limit) emptyList() else listOf("receipt-$limit"), receipts)
                        listOf(ChatStreamEvent.Content("""{"status":"complete","text":"All done"}"""),
                            ChatStreamEvent.Finished("stop"), ChatStreamEvent.Done)
                    } else {
                        assertTrue("Unexpected extra tool-enabled request", ++toolRequests <= limit - prefix)
                        listOf(ChatStreamEvent.ToolCallDelta(0, "last", "lookup", "{\"summary\":\"Read fixture\"}"),
                            ChatStreamEvent.Finished("tool_calls"), ChatStreamEvent.Done)
                    }
                }
            }
            assertEquals("returned", result.stopReason)
            assertEquals("All done", result.text)
            assertEquals(limit, lookup.calls)
            assertEquals(limit - prefix, toolRequests)
            assertEquals(1, finalRequests)
            assertEquals(0, attempt.toolRounds.remaining)
        }
    }

    @Test fun completedStepsCanReturnTheirResultWithNoRoundsLeft() {
        for ((mode, expected) in mapOf("lastTool" to "receipt-1", "assignment" to "Work")) {
            val budget = ToolRoundBudget(1)
            val lookup = Lookup()
            val result = harness(1, mode, budget).run(JSONObject().put("assignment", "Work"),
                ToolRegistry(listOf(lookup)), {}) { error("No model requested") }
            assertEquals("returned", result.stopReason)
            assertEquals(expected, result.text)
            assertEquals(1, lookup.calls)
            assertEquals(0, budget.remaining)
        }
    }

    @Test fun unfinishedStepsDoNotExecutePastTheBudget() {
        val lookup = Lookup()
        val result = harness(2, "lastTool", ToolRoundBudget(1)).run(JSONObject(), ToolRegistry(listOf(lookup)), {}) {
            error("No model requested")
        }
        assertEquals("round_limit", result.stopReason)
        assertEquals(1, lookup.calls)
    }
}
