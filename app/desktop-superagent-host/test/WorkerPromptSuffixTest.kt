package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only workers get the card-delivery rule; the master session gets its own prompt. */
class WorkerPromptSuffixTest {
    private val suffix = ModelText.text("harness/superagent-beta/worker/delivery")

    @Test
    fun workerPromptAppendsTheCardDeliveryRule() {
        val prompt = composedSessionPrompt(SessionRole.worker) { "BASE" }

        assertEquals("BASE\n\n$suffix", prompt)
        assertTrue(prompt.contains("card 工具"))
    }

    @Test
    fun orchestratorKeepsOnlyTheMasterPrompt() {
        val prompt = composedSessionPrompt(SessionRole.orchestrator) { "BASE" }

        assertEquals(betaMasterPrompt(), prompt)
        assertFalse(prompt.contains(suffix))
    }
}
