package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only beta workers get the card-delivery rule; the orchestrator and the old harness do not. */
class WorkerPromptSuffixTest {
    private val suffix = ModelText.text("harness/superagent-beta/worker/delivery")

    @Test
    fun betaWorkerPromptAppendsTheCardDeliveryRule() {
        val prompt = composedSessionPrompt(SessionRole.worker, null, { "BASE" }, suffix)

        assertEquals("BASE\n\n$suffix", prompt)
        assertTrue(prompt.contains("card 工具"))
    }

    @Test
    fun betaOrchestratorKeepsOnlyTheMasterPrompt() {
        val prompt = composedSessionPrompt(SessionRole.orchestrator, { "MASTER" }, { "BASE" }, suffix)

        assertEquals("MASTER", prompt)
        assertFalse(prompt.contains(suffix))
    }

    @Test
    fun oldHarnessWorkerHasNoRule() {
        val prompt = composedSessionPrompt(SessionRole.worker, null, { "BASE" }, null)

        assertEquals("BASE", prompt)
        assertFalse(prompt.contains("harness/superagent-beta/worker/delivery"))
    }
}
