package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only workers get the card-delivery rule, and computer-use workers also get the three behavior rules. */
class WorkerPromptSuffixTest {
    private val delivery = ModelText.text("harness/superagent-beta/worker/delivery")
    private val computerUse = ModelText.text("harness/superagent-beta/worker/computer-use")
    private val computerUseGroups = setOf("mcp.cua.read", "mcp.cua.mutate")

    @Test
    fun workerPromptAppendsTheCardDeliveryRule() {
        val prompt = composedSessionPrompt(SessionRole.worker, setOf("workspace.read"), computerUseGroups) { "BASE" }

        assertEquals("BASE\n\n$delivery", prompt)
        assertTrue(prompt.contains("card 工具"))
    }

    @Test
    fun computerUseWorkerPromptAppendsTheThreeRulesAfterDelivery() {
        val prompt = composedSessionPrompt(
            SessionRole.worker, setOf("workspace.read", "mcp.cua.mutate"), computerUseGroups) { "BASE" }

        assertEquals("BASE\n\n$delivery\n$computerUse", prompt)
        assertTrue(prompt.trimEnd().endsWith(delivery.trimEnd() + "\n\n" + computerUse.trimEnd()))
    }

    @Test
    fun orchestratorKeepsOnlyTheMasterPrompt() {
        val prompt = composedSessionPrompt(SessionRole.orchestrator, computerUseGroups, computerUseGroups) { "BASE" }

        assertEquals(betaMasterPrompt(), prompt)
        assertFalse(prompt.contains(delivery))
        assertFalse(prompt.contains(computerUse.trimEnd()))
    }
}
