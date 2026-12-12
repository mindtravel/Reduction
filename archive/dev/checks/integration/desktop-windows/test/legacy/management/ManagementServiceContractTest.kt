package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefResponseTools
import org.junit.Assert.fail
import org.junit.Test

/**
 * Red-until-integrated contract probes for the management surface that management.md specifies
 * but production does not expose yet. They deliberately fail with the missing capability instead
 * of silently skipping. The persistent invariants that already exist are covered by
 * ManagementQuestionBatchTest and ManagementCancellationFactsTest.
 */
class ManagementServiceContractTest {
    @Test fun mg01Mg03Mg06RequireAFixedListAndReconcilingJournal() {
        requireMembers("MG01/MG03/MG06", "com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementJournal",
            listOf("persist", "reconcile"))
        requireMembers("MG01/MG03/MG06", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManager",
            listOf("list", "read", "prepare", "apply", "resume", "operation"))
    }

    @Test fun cm02AndMg02RequireRestoreWithoutFakingAnswersOrApproval() {
        requireMembers("CM02/MG02", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManager",
            listOf("prepare", "apply"))
        requireAnyMember("CM02", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManager",
            listOf("restore", "archive"))
    }

    @Test fun cm04AndMg04KeepOperationIdsAndVersionsStable() {
        requireMembers("CM04/MG04", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagement",
            listOf("operationId"))
    }

    @Test fun cm07AndMg07Mg11Mg12RecheckAuthorizationAndRevocation() {
        requireAnyMember("CM07/MG07/MG11/MG12", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagement",
            listOf("authorization", "grant", "binding", "revoked"))
    }

    @Test fun cm10RoutesChiefDesktopAndPhoneToTheSameServiceWithoutStaffOrShell() {
        requireMembers("CM10", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementTools",
            listOf("register"))
        val declared = ChiefResponseTools::class.java.declaredFields.map { it.name }.toSet()
        val management = setOf("task_list", "task_read", "task_manage", "task_operation")
        val missing = management - declared
        if (missing.isNotEmpty()) {
            fail("CM10: Chief's real registry lacks management declarations $missing; actual fields=$declared. " +
                "Management must be available in planning, supervision and reporting, not only in a prompt.")
        }
        val staff = type("com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools") ?: return
        val leaked = members(staff).filter { it.startsWith("task_") }
        if (leaked.isNotEmpty()) {
            fail("CM10: Staff/shared WorkspaceTools must not expose management entries $leaked")
        }
    }

    @Test fun cm11RequiresRoleSelfAndGlobalScopeChecks() {
        requireAnyMember("CM11", "com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagement",
            listOf("role", "scope", "owner", "self"))
    }

    @Test fun cn08RequiresAClarifyingEffectEvidencePathAfterUnknown() {
        requireAnyMember("CN08", "com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets",
            listOf("clarifyCancellation", "confirmEffect", "observeEffect"))
    }

    private fun type(name: String): Class<*>? = runCatching { Class.forName(name) }.getOrNull()

    private fun members(type: Class<*>): Set<String> = buildSet {
        type.declaredMethods.forEach { add(it.name) }
        type.methods.forEach { add(it.name) }
        type.declaredFields.forEach { add(it.name) }
    }

    private fun requireMembers(requirement: String, className: String, required: List<String>) {
        val found = type(className)
        if (found == null) {
            fail("$requirement: production management entry $className is not integrated yet")
            return
        }
        val missing = required.filterNot { it in members(found) }
        if (missing.isNotEmpty()) {
            fail("$requirement: $className exists but lacks $missing. Add the documented capability or update this contract.")
        }
    }

    private fun requireAnyMember(requirement: String, className: String, names: List<String>) {
        val found = type(className)
        if (found == null) {
            fail("$requirement: production management entry $className is not integrated yet")
            return
        }
        val actual = members(found)
        if (names.none { candidate -> actual.any { it.contains(candidate, ignoreCase = true) } }) {
            fail("$requirement: $className has no member matching $names; actual=$actual")
        }
    }
}
