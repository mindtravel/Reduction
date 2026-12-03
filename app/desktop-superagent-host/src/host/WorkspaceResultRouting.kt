package com.mindtravel.reduction.plugin.standard.agentcompany

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceRef
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef

/** The host authorizes the read. The reference pins the originating reader. */
class WorkspaceResultRouting<R>(
    private val search: (WorkspaceRef, String?) -> R,
    private val readers: Map<String, (WorkspaceResultRef) -> R>
) {
    fun read(workspace: WorkspaceRef, query: String?, reference: WorkspaceResultRef?): R {
        if (reference == null) return search(workspace, query)
        require(query == null) { "Use a query or a workspace result reference" }
        require(reference.workspace == workspace) { "Result reference belongs to another workspace" }
        val reader = requireNotNull(readers[reference.harnessId]) { "Result harness is unavailable" }
        return reader(reference)
    }
}
