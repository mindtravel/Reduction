package com.mindtravel.reduction.checks.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.host.workspaceChoiceAbout
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceChoiceSummaryTest {
    @Test fun ws03AboutIsTheStoredSummaryFollowedByTheGrantFacts() {
        assertEquals("实验室的材料，可读写文件",
            workspaceChoiceAbout(WorkspaceSummary("实验室的材料", 1), AgentDirectory("/lab", true, projectId = "lab"),
                WorkspaceGrant()))
        assertEquals("暂无摘要，只读",
            workspaceChoiceAbout(null, AgentDirectory("/readonly", false, projectId = "readonly"), WorkspaceGrant()))
        assertEquals("管理和维护卡片，可读写文件，可写卡",
            workspaceChoiceAbout(WorkspaceSummary("管理和维护卡片", 1), AgentDirectory("/personal", true, projectId = "personal"),
                WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"))))
    }

    @Test fun ws03OnlyThePersonalWorkspaceShowsTheCardFact() {
        val nonPersonal = WorkspaceGrant(card = setOf("read", "edit", "deliver"))
        assertEquals("实验室的材料，可读写文件",
            workspaceChoiceAbout(WorkspaceSummary("实验室的材料", 1), AgentDirectory("/lab", true, projectId = "lab"), nonPersonal))
        assertEquals("暂无摘要，可读写文件",
            workspaceChoiceAbout(WorkspaceSummary("   ", 1), AgentDirectory("/personal", true, projectId = "personal"),
                WorkspaceGrant(personal = true, card = setOf("read"))))
    }
}
