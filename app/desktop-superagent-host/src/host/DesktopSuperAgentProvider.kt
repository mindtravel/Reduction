package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.FolderTaskFacts
import com.mindtravel.reduction.runtime.api.workflow.TaskHarness
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import java.io.File

internal fun desktopSuperAgentHarness(
    questionFile: File,
    activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean,
    sessionLog: Boolean = false,
    createRuntime: () -> DesktopSuperAgent,
): DesktopTaskHarness {
    val harness = SuperAgentHarness(questionFile, activePhone, receiveAnswer, sessionLog, createRuntime)
    return object : DesktopTaskHarness, TaskHarness by harness, FolderTaskFacts by harness.runtime {
        override fun bindAssistant(origin: DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                                   target: String, notify: Boolean, authority: WorkspaceAuthorization?) =
            harness.runtime.assistant(origin, turn, access, target, notify, authority)
    }
}
