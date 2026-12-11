package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.SuperAgentHarness
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.FolderTaskFacts
import com.mindtravel.reduction.runtime.api.workflow.TaskHarness
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding

internal fun desktopSuperAgentHarness(createRuntime: () -> DesktopSuperAgent): DesktopTaskHarness {
    val harness = SuperAgentHarness(createRuntime)
    return object : DesktopTaskHarness, TaskHarness by harness, FolderTaskFacts by harness.runtime {
        override fun bindAssistant(origin: DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                                   target: String, notify: Boolean, authority: WorkspaceAuthorization?) =
            AssistantToolsBinding(emptyList()) { it }
    }
}
