package com.mindtravel.reduction.checks.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.host.PERSONAL_WORKSPACE_ABOUT
import com.mindtravel.reduction.app.desktopsuperagent.host.topLevelNames
import com.mindtravel.reduction.app.desktopsuperagent.host.workspaceChoiceAbout
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummary
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WorkspaceChoiceSummaryTest {
    private val lab = AgentDirectory("/lab", true, projectId = "lab")

    @Test fun ws03AboutIsTheStoredSummaryFollowedByWhetherFilesMayChange() {
        assertEquals("实验室的材料，可读写文件", workspaceChoiceAbout(WorkspaceSummary("实验室的材料", 1), lab))
        assertEquals("旧项目，只读",
            workspaceChoiceAbout(WorkspaceSummary("旧项目", 1), AgentDirectory("/old", false, projectId = "old")))
    }

    @Test fun ws06ThePersonalGrantAlwaysReadsItsFixedDescription() {
        val personal = AgentDirectory("/personal", true, projectId = "personal")
        val grant = WorkspaceGrant(personal = true)
        assertEquals("用户的个人信息和全部卡片都在这里。做完的事要记成卡片，把成果作为附件交到这里", PERSONAL_WORKSPACE_ABOUT)
        assertEquals(PERSONAL_WORKSPACE_ABOUT, workspaceChoiceAbout(null, personal, grant = grant))
        assertEquals(PERSONAL_WORKSPACE_ABOUT, workspaceChoiceAbout(WorkspaceSummary("别的说法", 1), personal, listOf("a"), grant))
        // The workspace name alone does not select the fixed description.
        assertEquals("目录为空，没有文件，可读写文件", workspaceChoiceAbout(null, personal))
    }

    @Test fun ws04AWorkspaceWithoutASummaryShowsWhatItsFolderHolds() {
        val root = Files.createTempDirectory("ws04").toFile()
        try {
            assertEquals(emptyList<String>(), topLevelNames(root))
            assertEquals("目录为空，没有文件，可读写文件", workspaceChoiceAbout(null, lab, topLevelNames(root)))
            assertEquals("目录为空，没有文件，可读写文件", workspaceChoiceAbout(WorkspaceSummary("   ", 1), lab))
            File(root, "报销").mkdir(); File(root, "专利").mkdir()
            File(root, "总览.md").writeText("x"); File(root, ".git").mkdir()
            File(root, "一个名字特别特别特别特别特别特别特别特别长的文件夹").mkdir()
            val names = topLevelNames(root)
            assertEquals(listOf("一个名字特别特别特别特别特别特别特别特别长的文件…", "专利", "报销", "总览.md"), names)
            assertEquals("还没有摘要，目录里有：${names.joinToString("、")}，可读写文件", workspaceChoiceAbout(null, lab, names))
            // Once somebody wrote a summary, the listing is no longer shown.
            assertEquals("实验室的材料，可读写文件", workspaceChoiceAbout(WorkspaceSummary("实验室的材料", 1), lab, names))
            repeat(20) { File(root, "f$it").writeText("x") }
            assertEquals("等 24 项", topLevelNames(root).last())
            assertEquals(13, topLevelNames(root).size)
        } finally { root.deleteRecursively() }
    }
}
