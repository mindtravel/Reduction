package com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef

/** The result reference a workspace result names for the SuperAgent harness. */
fun AssistantWorkspaceRef.superAgentResultRef(resource: String) =
    WorkspaceResultRef("superagent", this, resource)
