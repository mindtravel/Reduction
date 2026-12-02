package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.settings.storage.AssistantWorkspaceAccess
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.core.workflow.TaskHarness
import com.mindtravel.reduction.core.workflow.WorkspaceAuthorization
import java.io.File

internal fun desktopSuperAgentHarness(
    questionFile: File,
    projects: () -> List<String>,
    activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean,
    createRuntime: () -> DesktopSuperAgent,
): DesktopTaskHarness {
    val harness = SuperAgentHarness(questionFile, projects, activePhone, receiveAnswer, createRuntime)
    return object : DesktopTaskHarness, TaskHarness by harness {
        override fun activity(limit: Int) = com.mindtravel.reduction.legacy.core.tools.AgentActivity.json(emptyList(), finishedLimit = limit)
        override fun activityDetail(target: com.mindtravel.reduction.legacy.core.tools.ActivityTarget): String = error("当前 Harness 没有此执行记录")
        override fun bindAssistant(origin: ChiefDispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                                   target: String, notify: Boolean, authority: WorkspaceAuthorization?) =
            harness.runtime.assistant(origin, turn, access, target, notify, authority)
    }
}
