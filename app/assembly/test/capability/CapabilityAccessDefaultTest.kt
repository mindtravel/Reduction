package com.mindtravel.reduction.app.assembly.capability

import com.mindtravel.reduction.runtime.api.capability.CapabilityActor
import com.mindtravel.reduction.runtime.api.capability.CapabilityContext
import com.mindtravel.reduction.runtime.api.capability.CapabilityId
import com.mindtravel.reduction.runtime.api.capability.CapabilityPhase
import com.mindtravel.reduction.runtime.api.capability.CapabilityReason
import com.mindtravel.reduction.runtime.permissions.CapabilityAccess
import org.junit.Assert.assertEquals
import org.junit.Test

/** Locks the production role/phase matrix, not a test-only override. */
class CapabilityAccessDefaultTest {
    private val access = CapabilityAccess()

    private fun context(actor: CapabilityActor, phase: CapabilityPhase) =
        CapabilityContext(
            capability = CapabilityId.WEB_SEARCH,
            actor = actor,
            phase = phase,
            workspaceId = "workspace-a",
            executionGeneration = "execution-1",
            deviceGeneration = "device-1",
            authorizationGeneration = "authorization-1",
            hostId = "host-a"
        )

    @Test fun orchestratorSearchIsAllowedForEveryDeclaredPhase() {
        for (phase in listOf(
            CapabilityPhase.PLAN,
            CapabilityPhase.SUPERVISE,
            CapabilityPhase.REPORT,
            CapabilityPhase.EXECUTE,
            CapabilityPhase.CONSULT
        )) {
            assertEquals(
                "Orchestrator $phase must be able to search",
                CapabilityReason.READY,
                access.evaluate(context(CapabilityActor.ORCHESTRATOR, phase), emptySet()).reason
            )
        }
    }

    @Test fun workerSearchIsAllowedOnlyDuringExecution() {
        assertEquals(
            CapabilityReason.READY,
            access.evaluate(context(CapabilityActor.WORKER, CapabilityPhase.EXECUTE), emptySet()).reason
        )
        for (phase in listOf(
            CapabilityPhase.PLAN,
            CapabilityPhase.SUPERVISE,
            CapabilityPhase.REPORT,
            CapabilityPhase.CONSULT
        )) {
            assertEquals(
                "Staff $phase must not inherit a Orchestrator stage",
                CapabilityReason.PHASE_NOT_SUPPORTED,
                access.evaluate(context(CapabilityActor.WORKER, phase), emptySet()).reason
            )
        }
    }

    @Test fun assistantDoesNotGainSearchFromOrchestratorOrStaffRoles() {
        for (phase in CapabilityPhase.entries) {
            assertEquals(
                "Assistant $phase must not gain search",
                CapabilityReason.ROLE_NOT_SUPPORTED,
                access.evaluate(context(CapabilityActor.ASSISTANT, phase), emptySet()).reason
            )
        }
    }

    @Test fun workspaceDenialNarrowsAnOtherwiseAllowedOrchestratorSearch() {
        val phase = CapabilityPhase.EXECUTE
        assertEquals(
            CapabilityReason.DENIED_BY_WORKSPACE,
            access.evaluate(
                context(CapabilityActor.ORCHESTRATOR, phase),
                setOf(CapabilityId.WEB_SEARCH.wire)
            ).reason
        )
    }
}
