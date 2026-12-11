package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ToolAuthorizationTest {
    private class Named(
        name: String,
        provider: CapabilityProvider,
        risk: CapabilityRisk
    ) : ChatTool {
        override val spec = ToolSpec(name, "测试工具", "text", "输入")
        override val metadata = CapabilityMetadata(risk = risk, provider = provider)
        override fun execute(argumentsJson: String) = argumentsJson
    }

    private fun cardRead() = ToolGroup.of(listOf(Named("read_card", CapabilityProvider.CARD, CapabilityRisk.READ)))
    private fun cardWrite() = ToolGroup.of(listOf(Named("card", CapabilityProvider.CARD, CapabilityRisk.MUTATE)))

    private fun grant(vararg groups: String, workspace: WorkspaceGrant = WorkspaceGrant()) =
        TicketGrant(workspace = workspace, groups = groups.toSet())

    @Test fun aGrantedGroupLetsItsMemberRun() {
        val group = cardRead()
        val grant = grant(group.id, workspace = WorkspaceGrant(card = setOf("read")))
        assertEquals(ToolDecision.Allowed, ToolAuthorization.decide(grant, group, "read_card", setOf(group.id)))
    }

    @Test fun theWorkspaceDenyListBeatsAGrantedGroup() {
        val group = cardWrite()
        val grant = grant(group.id, workspace = WorkspaceGrant(card = setOf("read"), denyTools = setOf("card")))
        val decision = ToolAuthorization.decide(grant, group, "card", setOf(group.id))
        assertEquals(ToolDenial.WORKSPACE_DENIED, (decision as ToolDecision.Denied).reason)
    }

    @Test fun anUnknownGroupIsRefusedEvenWhenTheGrantNamesIt() {
        val group = cardWrite()
        val decision = ToolAuthorization.decide(grant(group.id), group, "card", emptySet())
        assertEquals(ToolDenial.UNKNOWN_GROUP, (decision as ToolDecision.Denied).reason)
    }

    @Test fun aToolThatIsNotAMemberIsRefused() {
        val decision = ToolAuthorization.decide(grant("card.read"), cardRead(), "card", setOf("card.read"))
        assertEquals(ToolDenial.TOOL_NOT_IN_GROUP, (decision as ToolDecision.Denied).reason)
    }

    @Test fun aGroupThatWasNotGrantedIsRefused() {
        val decision = ToolAuthorization.decide(grant("card.read"), cardWrite(), "card", setOf("card.read", "card.mutate"))
        assertEquals(ToolDenial.GROUP_NOT_GRANTED, (decision as ToolDecision.Denied).reason)
    }

    @Test fun theMainReadOnlyGroupsCannotReachTheWriteGroup() {
        val main = grant("card.read", "workspace.read", "harness.main.read")
        assertEquals(ToolDecision.Allowed, ToolAuthorization.decide(main, cardRead(), "read_card", setOf("card.read", "card.mutate")))
        val write = ToolAuthorization.decide(main, cardWrite(), "card", setOf("card.read", "card.mutate"))
        assertEquals(ToolDenial.GROUP_NOT_GRANTED, (write as ToolDecision.Denied).reason)
    }

    @Test fun anOldCapabilityListStillAllowsTheNamedTool() {
        val grant = TicketGrant(capabilities = setOf("read_card"))
        assertEquals(ToolDecision.Allowed, ToolAuthorization.decide(grant, cardRead(), "read_card", setOf("card.read")))
    }

    @Test fun aMigratedOldTicketKeepsTheOldGateExactly() {
        val grant = TicketGrant.legacy(WorkspaceGrant(card = setOf("read")))
        assertTrue(ToolAuthorization.decide(grant, cardRead(), "read_card", setOf("card.read")).allowed)
        assertTrue(ToolAuthorization.decide(grant, cardWrite(), "card", setOf("card.mutate")).allowed)
    }

    @Test fun theDecisionIsPureAndDoesNotReadProcessPolicy() {
        val group = cardRead()
        val denied = grant("card.mutate", workspace = WorkspaceGrant(card = setOf("read"), denyTools = setOf("read_card")))
        val allowed = grant("card.read", workspace = WorkspaceGrant(card = setOf("read")))
        assertFalse(ToolAuthorization.decide(denied, group, "read_card", setOf(group.id)).allowed)
        assertTrue(ToolAuthorization.decide(allowed, group, "read_card", setOf(group.id)).allowed)
        assertFalse(ToolAuthorization.decide(denied, group, "read_card", setOf(group.id)).allowed)
    }

    @Test fun aTicketThatOnlyHadOldCapabilitiesStillReadsAndKeepsNoGroups() {
        val old = JSONObject()
            .put("workspace", JSONObject().put("card", JSONArray().put("read")))
            .put("capabilities", JSONArray().put("read_card"))
        val read = TicketGrant.fromJson(old)
        assertEquals(setOf("read_card"), read.capabilities)
        assertEquals(emptySet<String>(), read.groups)
        assertEquals(ToolDecision.Allowed, ToolAuthorization.decide(read, cardRead(), "read_card", setOf("card.read")))
    }

    @Test fun theDocumentedToolGrantEdgesMatchRealDecisions() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val traces = JSONArray().put(traceReadAllowed()).put(traceWorkspaceDenied())
            .put(traceUnknownGroup()).put(traceLegacyAllowed()).put(traceLegacyDenied())
        val output = File(root, "runtime/tool/build/tool-groups-trace.json")
        output.parentFile.mkdirs()
        output.writeText(JSONObject().put("traces", traces).toString(2))

        val checker = File(root, "dev/checks/runtime/tool/tool-groups.mjs")
        val check = ProcessBuilder("node", checker.absolutePath, output.absolutePath)
            .redirectErrorStream(true).start()
        val evidence = check.inputStream.bufferedReader().use { it.readText() }
        assertEquals(evidence, 0, check.waitFor())
    }

    private fun traceReadAllowed(): JSONArray {
        val group = cardRead()
        val granted = TicketGrant.parse(grant(group.id, workspace = WorkspaceGrant(card = setOf("read"))).toJson().toString())
        val decision = ToolAuthorization.decide(granted, group, "read_card", setOf(group.id))
        assertTrue(decision.allowed)
        return JSONArray()
            .put(observation("TG01", "Registered", JSONObject().put("group", group.id).put("members", JSONArray(group.members.sorted()))))
            .put(observation("TG02", "Granted", JSONObject().put("groups", JSONArray(granted.groups.sorted()))))
            .put(observation("TG03", "Allowed", JSONObject().put("allowed", decision.allowed)))
    }

    private fun traceWorkspaceDenied(): JSONArray {
        val group = cardWrite()
        val granted = grant(group.id, workspace = WorkspaceGrant(card = setOf("read"), denyTools = setOf("card")))
        val decision = ToolAuthorization.decide(granted, group, "card", setOf(group.id))
        assertEquals(ToolDenial.WORKSPACE_DENIED, (decision as ToolDecision.Denied).reason)
        return JSONArray()
            .put(observation("TG01", "Registered", JSONObject().put("group", group.id)))
            .put(observation("TG02", "Granted", JSONObject().put("groups", JSONArray(granted.groups.sorted()))))
            .put(observation("TG04", "Denied", JSONObject().put("reason", decision.reason.name)))
    }

    private fun traceUnknownGroup(): JSONArray {
        val group = cardWrite()
        val granted = grant(group.id)
        val decision = ToolAuthorization.decide(granted, group, "card", emptySet())
        assertEquals(ToolDenial.UNKNOWN_GROUP, (decision as ToolDecision.Denied).reason)
        return JSONArray()
            .put(observation("TG01", "Registered", JSONObject().put("group", group.id)))
            .put(observation("TG02", "Granted", JSONObject().put("groups", JSONArray(granted.groups.sorted()))))
            .put(observation("TG06", "Denied", JSONObject().put("reason", decision.reason.name).put("knownGroups", JSONArray())))
    }

    private fun traceLegacyAllowed(): JSONArray {
        val group = cardRead()
        val legacy = TicketGrant.parse(TicketGrant.legacy(WorkspaceGrant(card = setOf("read"))).toJson().toString())
        assertEquals(emptySet<String>(), legacy.groups)
        val decision = ToolAuthorization.decide(legacy, group, "read_card", setOf(group.id))
        assertTrue(decision.allowed)
        return JSONArray()
            .put(observation("TG05", "Legacy", JSONObject().put("capabilities", JSONArray(legacy.capabilities.sorted()))))
            .put(observation("TG07", "Allowed", JSONObject().put("allowed", decision.allowed)))
    }

    private fun traceLegacyDenied(): JSONArray {
        val group = cardRead()
        val legacy = TicketGrant.parse(TicketGrant.legacy(
            WorkspaceGrant(card = setOf("read"), denyTools = setOf("read_card"))).toJson().toString())
        val decision = ToolAuthorization.decide(legacy, group, "read_card", setOf(group.id))
        assertEquals(ToolDenial.WORKSPACE_DENIED, (decision as ToolDecision.Denied).reason)
        return JSONArray()
            .put(observation("TG05", "Legacy", JSONObject().put("capabilities", JSONArray(legacy.capabilities.sorted()))))
            .put(observation("TG08", "Denied", JSONObject().put("reason", decision.reason.name)))
    }

    private fun observation(event: String, state: String, evidence: JSONObject) = JSONObject()
        .put("event", event).put("state", state).put("evidence", evidence)
}
