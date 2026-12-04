package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.standard.chat.tools.AssistantTools

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the legacy Assistant tool registry used when the user selects Legacy.
 * The desktop SuperAgent entry test covers rejection of these arguments at Source ingress.
 */
class SuperAgentAssistantBoundaryTest {
    @Test fun explicitlyBoundLegacyAssistantUsesItsOwnDirectTicketProvider() {
        val fixture = Fixture()
        val result = fixture.registry.executeWithOutcome(
            "send_request",
            JSONObject().put("workspace", PROJECT).put("message", "Compare the two papers").toString()
        )

        assertEquals(ToolExecution.Status.SUCCEEDED, result.status)
        val dispatch = fixture.legacy.calls.single()
        assertEquals(PROJECT, dispatch.getString("project"))
        assertEquals("Compare the two papers", dispatch.getString("goal"))
        assertTrue(fixture.cardReads.isEmpty())
    }

    @Test fun saB02ModelCannotSupplyAnOriginMessageIdentity() {
        val fixture = Fixture()
        val result = fixture.registry.executeWithOutcome(
            "send_request",
            JSONObject().put("workspace", PROJECT).put("message", "Compare the two papers")
                .put("originMessageId", "forged-origin").toString()
        )

        assertEquals("SA-B02: model-supplied origin identity is not a public tool parameter",
            ToolExecution.Status.FAILED, result.status)
        assertEquals("invalid_arguments", result.errorCode)
        assertTrue("SA-B02: rejection must precede dispatch", fixture.legacy.calls.isEmpty())
        assertTrue(fixture.cardReads.isEmpty())
    }

    @Test fun saB03ModelCannotClaimTheHumanActor() {
        val fixture = Fixture()
        val result = fixture.registry.executeWithOutcome(
            "send_request",
            JSONObject().put("workspace", PROJECT).put("message", "Compare the two papers")
                .put("actor", "human").toString()
        )

        assertEquals("SA-B03: actor identity must come from the host",
            ToolExecution.Status.FAILED, result.status)
        assertEquals("invalid_arguments", result.errorCode)
        assertTrue("SA-B03: rejection must precede dispatch", fixture.legacy.calls.isEmpty())
        assertTrue(fixture.cardReads.isEmpty())
    }

    @Test fun saB04AuthorizedCardReadReturnsTheBodyWithoutDispatching() {
        val fixture = Fixture()
        val result = fixture.registry.executeWithOutcome(
            "read_card", JSONObject().put("card_ref", AUTHORIZED_CARD).toString()
        )

        assertEquals("SA-B04: the retained card-reading path must actually execute",
            ToolExecution.Status.SUCCEEDED, result.status)
        assertEquals(CARD_BODY, result.text)
        assertEquals(listOf(AUTHORIZED_CARD), fixture.cardReads)
        assertTrue("SA-B04: reading a named card must not submit a task", fixture.legacy.calls.isEmpty())
    }

    @Test fun saB05UnauthorizedCardReadNeverReachesTheReaderOrDispatch() {
        val fixture = Fixture()
        val result = fixture.registry.executeWithOutcome(
            "read_card", JSONObject().put("card_ref", "Private unnamed card").toString()
        )

        assertEquals("SA-B05: the retained card permission boundary must reject an unnamed card",
            ToolExecution.Status.FAILED, result.status)
        assertTrue("SA-B05: denial must precede the reader", fixture.cardReads.isEmpty())
        assertTrue("SA-B05: denial must not submit a task", fixture.legacy.calls.isEmpty())
    }

    private class Fixture {
        val legacy = RecordingLegacyTicketProvider()
        val cardReads = mutableListOf<String>()
        val registry = ToolRegistry(AssistantTools(
            legacy,
            readNamedCard = { name -> cardReads += name; CARD_BODY },
            mayReadCard = { name -> name == AUTHORIZED_CARD }
        ).tools())
    }

    /** A passive external port: no policy, routing, idempotency, or lifecycle logic. */
    private class RecordingLegacyTicketProvider : ChatTool {
        val calls = mutableListOf<JSONObject>()
        override val spec = ToolSpec(
            "delegate_task", "Legacy direct ticket submission",
            listOf(ToolParam("project", "Isolated workspace", choices = listOf(PROJECT)),
                ToolParam("goal", "Delivery objective", required = false))
        )

        override fun execute(argumentsJson: String): String {
            calls += JSONObject(argumentsJson)
            return JSONObject().put("ticket", "11111111-1111-4111-8111-111111111111")
                .put("status", "queued").toString()
        }
    }

    private companion object {
        const val PROJECT = "isolated-workspace"
        const val AUTHORIZED_CARD = "User named card"
        const val CARD_BODY = "Original card body preserved by the existing read port."
    }
}
