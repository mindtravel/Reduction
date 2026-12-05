package com.mindtravel.reduction.checks.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.host.topLevelNames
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

    @Test fun ws04AWorkspaceWithoutASummaryIsDescribedByItsTopLevelNames() {
        val root = java.nio.file.Files.createTempDirectory("ws04").toFile()
        try {
            assertEquals(emptyList<String>(), topLevelNames(root))
            java.io.File(root, "报销").mkdir(); java.io.File(root, "专利").mkdir()
            java.io.File(root, "总览.md").writeText("x"); java.io.File(root, ".git").mkdir()
            java.io.File(root, "一个名字特别特别特别特别特别特别特别特别长的文件夹").mkdir()
            val names = topLevelNames(root)
            assertEquals(listOf("一个名字特别特别特别特别特别特别特别特别长的文件…", "专利", "报销", "总览.md"), names)
            val lab = AgentDirectory(root.path, true, projectId = "lab")
            assertEquals("还没有摘要，目录里有：${names.joinToString("、")}，可读写文件",
                workspaceChoiceAbout(null, lab, WorkspaceGrant(), names))
            // Once somebody wrote a summary, the listing is no longer shown.
            assertEquals("实验室的材料，可读写文件",
                workspaceChoiceAbout(WorkspaceSummary("实验室的材料", 1), lab, WorkspaceGrant(), names))
            repeat(20) { java.io.File(root, "f$it").writeText("x") }
            assertEquals("等 24 项", topLevelNames(root).last())
            assertEquals(13, topLevelNames(root).size)
        } finally { root.deleteRecursively() }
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
