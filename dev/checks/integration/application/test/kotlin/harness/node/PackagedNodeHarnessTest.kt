package com.mindtravel.reduction.checks.application.harness.node

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.NodeReview
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.PackagedNodeHarness
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.WorkspaceNodeAttempt
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CancellationException

class PackagedNodeHarnessTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun harness(steps: Int, result: String): PackagedNodeHarness {
        val packages = CapabilityPackages(temporary.newFolder())
        val actions = JSONArray()
        repeat(steps) { actions.put(JSONObject().put("tool", "lookup").put("arguments", JSONObject())) }
        val manifest = JSONObject().put("id", "ext-node").put("apiVersion", 1).put("version", 1)
            .put("kind", "harness").put("name", "Node").put("description", "Node continuation fixture")
            .put("provider", JSONObject().put("steps", actions).put("result", result))
        packages.install(manifest, false)
        packages.enable("ext-node", true)
        return PackagedNodeHarness(packages, checkNotNull(packages.active("harness")))
    }

    private class Lookup : ChatTool {
        override val spec = ToolSpec("lookup", "Look up a fixture", emptyList())
        var calls = 0
        override fun execute(argumentsJson: String): String = "receipt-" + ++calls
    }

    @Test fun fortyPackagedStepsAndTwoModelPagesContinueWithoutRepeatingTheSteps() {
        val runner = harness(40, "model")
        val lookup = Lookup()
        val tools = ToolRegistry(listOf(lookup))
        var page = 0
        WorkspaceNodeAttempt().use { attempt ->
            repeat(2) {
                var requests = 0
                val result = runner.run(JSONObject().put("assignment", "Work"), tools, {}) { input ->
                    assertEquals("receipt-40", input.getString("harnessToolResult"))
                    val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, input.toString())), tools.specs())
                    attempt.runPage(request, tools, true, {}, { NodeReview() }) { outgoing ->
                        assertTrue(outgoing.tools.isNotEmpty())
                        val receipts = outgoing.messages.filter { it.role == Role.TOOL }
                        assertEquals(page * 30 + requests, receipts.size)
                        if (requests++ < 30) listOf(
                            ChatStreamEvent.ToolCallDelta(0, "page-" + page + "-call-" + requests, "lookup", """{"summary":"Read fixture"}"""),
                            ChatStreamEvent.Finished("tool_calls"), ChatStreamEvent.Done)
                        else listOf(ChatStreamEvent.Content(if (page == 0) """{"_read":"fixture","offset":4000}""" else "All done"),
                            ChatStreamEvent.Finished("stop"), ChatStreamEvent.Done)
                    }
                }
                if (page == 0) assertNotNull(result.pageRequest)
                else { assertEquals("returned", result.stopReason); assertEquals("All done", result.text) }
                assertEquals(31, requests)
                page++
            }
        }
        assertEquals(100, lookup.calls)
    }

    @Test fun completedStepsCanReturnTheirActualResultPastTheFormerLimit() {
        for ((mode, expected) in mapOf("lastTool" to "receipt-40", "assignment" to "Work")) {
            val lookup = Lookup()
            val result = harness(40, mode).run(JSONObject().put("assignment", "Work"),
                ToolRegistry(listOf(lookup)), {}) { error("No model requested") }
            assertEquals("returned", result.stopReason)
            assertEquals(expected, result.text)
            assertEquals(40, lookup.calls)
        }
    }

    @Test fun cancellationDuringPackagedStepsPreventsLaterEffects() {
        val signal = CancelSignal()
        val lookup = Lookup()
        assertThrows(CancellationException::class.java) {
            harness(40, "lastTool").run(JSONObject(), ToolRegistry(listOf(lookup)), {
                if (lookup.calls == 7) signal.cancel()
                signal.ensureActive()
            }) { error("No model requested") }
        }
        assertEquals(7, lookup.calls)
    }
}
