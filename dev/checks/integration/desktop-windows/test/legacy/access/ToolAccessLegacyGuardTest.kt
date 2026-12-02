package com.mindtravel.reduction.checks.desktopwindows.legacy.access

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefResponseTools
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementAction
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementAuthorization
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementCapability
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementHost
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementTools
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Existing production guards that an actor/manifest refactor must preserve. No real service is called. */
class ToolAccessLegacyGuardTest {
    @Test fun staffCannotManageEvenWhenItsGrantContainsEveryCapability() {
        val host = RecordingManagementHost()
        val tools = TaskManagementTools({ host }, { grant("staff") }).tools()
        val registry = ToolRegistry(tools)
        for (name in listOf("task_list", "task_read", "task_manage", "task_operation")) {
            val result = registry.executeWithOutcome(name, "{}")
            assertEquals(name, ToolExecution.Status.FAILED, result.status)
            assertEquals(name, "permission", result.errorCode)
        }
        assertEquals("Denied actor must not enter the effect port", 0, host.calls)
    }

    @Test fun chiefWithAHostGrantCanListThroughTheSameProductionAdapter() {
        val host = RecordingManagementHost()
        val registry = ToolRegistry(TaskManagementTools({ host }, { grant("chief") }).tools())
        val result = registry.executeWithOutcome("task_list", "{}")
        assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
        assertEquals(1, host.calls)
        assertEquals("chief", host.lastRole)
    }

    @Test fun callerSuppliedRoleCannotReplaceTheHostIssuedStaffGrant() {
        val host = RecordingManagementHost()
        val registry = ToolRegistry(TaskManagementTools({ host }, { grant("staff") }).tools())
        val result = registry.executeWithOutcome("task_list",
            """{"role":"chief","principal":"host","global":true,"capabilities":["LIST","MANAGE"]}""")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals(0, host.calls)
    }

    @Test fun workspaceRevocationStopsAPreviouslyReturnedToolHandle() {
        var live = WorkspaceGrant()
        val effect = RecordingTool()
        val catalog = WorkspaceTools({ live }) {}
        catalog.register(effect)
        val retained = catalog.tools.single()
        val registry = ToolRegistry(listOf(retained))
        assertEquals(ToolExecution.Status.SUCCEEDED, registry.executeWithOutcome("calculator", "{}").status)
        assertEquals(1, effect.calls)
        live = live.copy(denyTools = setOf("calculator"))
        assertEquals(listOf("calculator"), catalog.tools.map { it.spec.name })
        val denied = registry.executeWithOutcome("calculator", "{}")
        assertEquals("permission", denied.errorCode)
        assertEquals("No second effect after revoke", 1, effect.calls)
    }

    @Test fun aNewGrantDoesNotWidenAnAlreadyDeniedBinding() {
        var live = WorkspaceGrant(denyTools = setOf("calculator"))
        val effect = RecordingTool()
        val old = WorkspaceTools({ live }) {}
        old.register(effect)
        live = WorkspaceGrant()
        assertEquals(listOf("calculator"), old.tools.map { it.spec.name })
        val denied = ToolRegistry(old.tools).executeWithOutcome("calculator", "{}")
        assertEquals("permission", denied.errorCode)
        assertEquals(0, effect.calls)
        val fresh = WorkspaceTools({ live }) {}
        fresh.register(effect)
        assertEquals(ToolExecution.Status.SUCCEEDED,
            ToolRegistry(fresh.tools).executeWithOutcome("calculator", "{}").status)
        assertEquals(1, effect.calls)
    }

    @Test fun taskGrantRevocationIsCheckedAfterDeclarationsWereRead() {
        val host = RecordingManagementHost()
        var current = grant("chief")
        val registry = ToolRegistry(TaskManagementTools({ host }, { current }).tools())
        assertTrue(registry.specs().any { it.name == "task_list" })
        current = grant("staff")
        assertEquals("permission", registry.executeWithOutcome("task_list", "{}").errorCode)
        assertEquals(0, host.calls)
    }

    @Test fun aCompositeChiefNameCollisionFailsBeforeModelOrToolExecution() {
        var modelCalls = 0
        val duplicate = RecordingTool("submit_plan")
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                modelCalls++
                error("Duplicate names must be rejected before model streaming")
            }
        }
        val failure = assertThrows(ModelFailure::class.java) {
            ChiefResponseTools.BusinessTurn(ToolRegistry(listOf(duplicate))).use { reads ->
                ChiefResponseTools.request(gateway, ChatRequest("", "fixture", emptyList(), emptyList()),
                    ChiefResponseTools.plan, false, business = reads)
            }
        }
        assertEquals(ModelFailureKind.INVALID_INPUT, failure.kind)
        assertEquals(0, modelCalls)
        assertEquals(0, duplicate.calls)
    }

    @Test fun duplicateBusinessRegistrationsFailBeforeAnyEffect() {
        val first = RecordingTool()
        val second = RecordingTool()
        val catalog = WorkspaceTools({ WorkspaceGrant() }) {}
        catalog.register(first)
        assertThrows(IllegalArgumentException::class.java) { catalog.register(second) }
        assertThrows(IllegalArgumentException::class.java) { ToolRegistry(listOf(first, second)) }
        assertEquals(0, first.calls + second.calls)
    }

    private fun grant(role: String) = ManagementAuthorization(
        principal = "synthetic-test-principal", role = role, global = true,
        bindings = mapOf("fixture" to setOf("/synthetic-workspace")),
        capabilities = ManagementCapability.entries.toSet(),
        actions = ManagementAction.entries.toSet(), epoch = 1L)

    private class RecordingTool(name: String = "calculator") : ChatTool {
        override val spec = ToolSpec(name, "Synthetic effect witness", emptyList())
        var calls = 0
        override fun execute(argumentsJson: String): String {
            calls++
            return "fixture-result"
        }
    }

    /** Only the host effect port is fake; TaskManagementTools performs the real authorization. */
    private class RecordingManagementHost : TaskManagementHost {
        var calls = 0
        var lastRole: String? = null
        private fun effect(authorization: ManagementAuthorization): JSONObject {
            calls++
            lastRole = authorization.role
            return JSONObject().put("status", "ok").put("items", JSONArray())
        }
        override fun list(authorization: ManagementAuthorization, request: JSONObject) = effect(authorization)
        override fun read(authorization: ManagementAuthorization, ref: String) = effect(authorization)
        override fun prepare(authorization: ManagementAuthorization, request: JSONObject) = effect(authorization)
        override fun apply(authorization: ManagementAuthorization, operationId: String, request: JSONObject) = effect(authorization)
        override fun resume(authorization: ManagementAuthorization, operationId: String, request: JSONObject) = effect(authorization)
        override fun operation(authorization: ManagementAuthorization, operationId: String) = effect(authorization)
    }
}
