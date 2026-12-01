package com.mindtravel.reduction.agentcompany

import com.mindtravel.reduction.core.workflow.*

/** Shared conversation trust boundary, independent of the selected execution harness. */
class OriginalMessageVerifier(private val host: WorkspaceOriginalAccess) : WorkspaceOriginalAccess {
    override fun <T> withAuthorizedMessage(workspace: WorkspaceRef, reference: OriginalMessageRef,
                                          accept: (PersistedSourceMessage) -> T): T {
        var entered = false
        val result = host.withAuthorizedMessage(workspace, reference) { original ->
            check(!entered) { "The trusted host invoked one ingress more than once" }
            entered = true
            require(original.ref == reference) { "The persisted message does not match the requested source identity" }
            require(original.role == SourceMessageRole.USER) { "Only a persisted user message can enter the Assistant Source" }
            require(original.actorId.isNotBlank() && original.actorId.none(Char::isISOControl)) { "Invalid user actor identity" }
            require(original.originals.map { it.id }.distinct().size == original.originals.size) { "Duplicate original attachment identity" }
            accept(original)
        }
        check(entered) { "The trusted host returned without submitting the verified message" }
        return result
    }
}
