package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** docs/plugin/harness/tool-access.md TA02: the complete Chief catalog must reject collisions. */
class ChiefToolCompositionTest {
    @Test fun aBusinessToolCannotShadowStageMaterialReadsEvenWhenNoPageIsOpen() =
        rejects(ChiefResponseTools.plan, cardName = "read_material")

    @Test fun cardAndManagementRegistriesCannotShadowEachOther() =
        rejects(ChiefResponseTools.report, "shared_lookup", "shared_lookup")

    // CardReads versus submit_plan is already covered by ToolAccessLegacyGuardTest.
    @Test fun managementCannotShadowPlanSubmission() =
        rejects(ChiefResponseTools.plan, managementName = ChiefResponseTools.plan.name)

    @Test fun cardReadsCannotShadowReportSubmission() =
        rejects(ChiefResponseTools.report, cardName = ChiefResponseTools.report.name)

    @Test fun managementCannotShadowReportSubmission() =
        rejects(ChiefResponseTools.report, managementName = ChiefResponseTools.report.name)

    @Test fun cardReadsCannotShadowSupervisionSubmission() =
        rejects(ChiefResponseTools.supervise, cardName = ChiefResponseTools.supervise.name)

    @Test fun managementCannotShadowSupervisionSubmission() =
        rejects(ChiefResponseTools.supervise, managementName = ChiefResponseTools.supervise.name)

    @Test fun distinctRegistriesDeliverReceiptsBeforeTheReportCanBeSubmitted() {
        val card = RecordingTool("fixture_card_read", "card")
        val management = RecordingTool("fixture_management_read", "management")
        var modelCalls = 0
        var submissions = 0
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                assertEquals(setOf(card.spec.name, management.spec.name, ChiefResponseTools.report.name),
                    request.tools.map { it.name }.toSet())
                assertEquals(3, request.tools.size)
                when (modelCalls++) {
                    0 -> {
                        assertTrue(request.messages.none { it.role == Role.TOOL })
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "card-call", card.spec.name,
                            """{"summary":"Read card fixture","tag":"one"}"""))
                        onEvent(ChatStreamEvent.ToolCallDelta(1, "management-call", management.spec.name,
                            """{"summary":"Read management fixture","tag":"two"}"""))
                        onEvent(ChatStreamEvent.ToolCallDelta(2, "early-report", ChiefResponseTools.report.name,
                            """{"report":"Results not yet received"}"""))
                    }
                    1 -> {
                        val receipts = request.messages.filter { it.role == Role.TOOL }.associateBy { it.toolCallId }
                        assertEquals(setOf("card-call", "management-call", "early-report"), receipts.keys)
                        assertEquals("card:one", receipts.getValue("card-call").content)
                        assertEquals("management:two", receipts.getValue("management-call").content)
                        assertEquals("deferred", JSONObject(receipts.getValue("early-report").content!!).getString("status"))
                        assertEquals(1, card.calls)
                        assertEquals(1, management.calls)
                        assertEquals(0, submissions)
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "accepted-report", ChiefResponseTools.report.name,
                            """{"report":"Both actual receipts observed"}"""))
                    }
                    else -> fail("Unexpected model round")
                }
                onEvent(ChatStreamEvent.Finished("tool_calls"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        val answer = ChiefResponseTools.BusinessTurn(ToolRegistry(listOf(card))).use { reads ->
            ChiefResponseTools.request(gateway, base(), ChiefResponseTools.report, false,
                business = reads, management = ToolRegistry(listOf(management))) {
                submissions++
                assertEquals("Both actual receipts observed", it.getString("report"))
            }
        }
        assertEquals("Both actual receipts observed", JSONObject(answer).getString("report"))
        assertEquals(2, modelCalls)
        assertEquals(1, submissions)
        assertEquals(1, card.calls)
        assertEquals(1, management.calls)
        println("TA01/TA03 TC05/TC08: two real registries, two model rounds, both linked receipts, early report deferred, one accepted submission")
    }

    private fun rejects(output: ToolSpec, cardName: String? = null, managementName: String? = null) {
        val card = cardName?.let { RecordingTool(it, "card") }
        val management = managementName?.let { RecordingTool(it, "management") }
        var modelCalls = 0
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                modelCalls++
                onEvent(ChatStreamEvent.Content("The conflicting declaration reached the external model boundary"))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        val failure = assertThrows("TA02: complete catalog must reject duplicates before model or effects", ModelFailure::class.java) {
            ChiefResponseTools.BusinessTurn(ToolRegistry(listOfNotNull(card))).use { reads ->
                ChiefResponseTools.request(gateway, base(), output, false, business = reads,
                    management = management?.let { ToolRegistry(listOf(it)) })
            }
        }
        assertEquals(ModelFailureKind.INVALID_INPUT, failure.kind)
        assertEquals("TA02: no external model request", 0, modelCalls)
        assertEquals("TA02: neither competing tool may run", 0, (card?.calls ?: 0) + (management?.calls ?: 0))
        println("TA02: output=${output.name}, card=$cardName, management=$managementName, model=0, effects=0, kind=${failure.kind}")
    }

    private fun base() = ChatRequest("", "composition-fixture",
        listOf(ChatMessage(Role.USER, "Inspect both fixture receipts and then report")), emptyList())

    private class RecordingTool(name: String, private val marker: String) : ChatTool {
        override val spec = ToolSpec(name, "Independent fixture effect", listOf(ToolParam("tag", "Receipt tag")))
        var calls = 0
        override fun execute(argumentsJson: String): String {
            calls++
            return marker + ":" + JSONObject(argumentsJson).getString("tag")
        }
    }
}
