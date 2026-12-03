package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.runtime.api.capability.CapabilityActor
import com.mindtravel.reduction.runtime.api.capability.CapabilityContext
import com.mindtravel.reduction.runtime.api.capability.CapabilityId
import com.mindtravel.reduction.runtime.api.capability.CapabilityPhase
import com.mindtravel.reduction.runtime.api.capability.CapabilityReason
import java.security.MessageDigest

/**
 * Role and phase upper limits, plus the workspace deny list. This layer only judges facts it
 * owns: it never guesses a provider, reads a key or creates an HTTP client.
 *
 * [compiled] is injectable so an upgraded role matrix can be tested before the bundled
 * `tools.json` default changes. Production always reads the same [WorkflowPolicy] as tool
 * registration; the two cannot drift into separate permission systems.
 */
class CapabilityAccess(
    private val compiled: (CapabilityActor, CapabilityId) -> Boolean = { actor, capability ->
        val role = actor.workflowRole()
        role != null && WorkflowPolicy.allows(role, capability.wire)
    },
    private val phases: Map<Pair<CapabilityActor, CapabilityId>, Set<CapabilityPhase>> = DEFAULT_PHASES
) {
    data class Decision(val allowed: Boolean, val reason: CapabilityReason)

    fun compileTimeAllows(actor: CapabilityActor, capability: CapabilityId): Boolean = compiled(actor, capability)

    fun phaseAllows(actor: CapabilityActor, capability: CapabilityId, phase: CapabilityPhase): Boolean =
        phase in phases[actor to capability].orEmpty()

    /**
     * The evaluation order is stable and explainable: role, then phase, then workspace.
     * A workspace denial cannot widen what the role upper limit already refuses.
     */
    fun evaluate(context: CapabilityContext, workspaceDeniedTools: Set<String>): Decision = when {
        !compileTimeAllows(context.actor, context.capability) ->
            Decision(false, CapabilityReason.ROLE_NOT_SUPPORTED)
        !phaseAllows(context.actor, context.capability, context.phase) ->
            Decision(false, CapabilityReason.PHASE_NOT_SUPPORTED)
        context.capability.wire in workspaceDeniedTools ->
            Decision(false, CapabilityReason.DENIED_BY_WORKSPACE)
        else -> Decision(true, CapabilityReason.READY)
    }

    /** Recheck after declaration. Any revocation becomes permission_denied, not a silent retry. */
    fun recheck(context: CapabilityContext, workspaceDeniedTools: Set<String>): Decision {
        val current = evaluate(context, workspaceDeniedTools)
        return if (current.allowed) current else Decision(false, CapabilityReason.PERMISSION_DENIED)
    }

    companion object {
        /**
         * First version: authorised Orchestrator planning/supervision/reporting/execution/consultation and
         * Staff execution. Assistant delegation does not gain search merely because this feature exists.
         */
        val DEFAULT_PHASES: Map<Pair<CapabilityActor, CapabilityId>, Set<CapabilityPhase>> = mapOf(
            (CapabilityActor.ORCHESTRATOR to CapabilityId.WEB_SEARCH) to setOf(
                CapabilityPhase.PLAN,
                CapabilityPhase.SUPERVISE,
                CapabilityPhase.REPORT,
                CapabilityPhase.EXECUTE,
                CapabilityPhase.CONSULT
            ),
            (CapabilityActor.WORKER to CapabilityId.WEB_SEARCH) to setOf(CapabilityPhase.EXECUTE)
        )

        /** Workspace generation covers exactly the facts that can revoke a search call. */
        fun workspaceGeneration(workspaceId: String, deniedTools: Set<String>): String {
            val canonical = buildString {
                append("workspace=").append(workspaceId).append('\n')
                append("denied=").append(deniedTools.sorted().joinToString(","))
            }
            return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

fun CapabilityActor.workflowRole(): WorkflowRole? = when (this) {
    CapabilityActor.ASSISTANT -> WorkflowRole.ASSISTANT
    CapabilityActor.ORCHESTRATOR -> WorkflowRole.ORCHESTRATOR
    CapabilityActor.WORKER -> WorkflowRole.WORKER
    CapabilityActor.WINDOWS_API_STAFF -> WorkflowRole.WINDOWS_API
    CapabilityActor.WINDOWS_CODEX_STAFF -> WorkflowRole.WINDOWS_CODEX
    CapabilityActor.PERSONAL -> WorkflowRole.PERSONAL
}
