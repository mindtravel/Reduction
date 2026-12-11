package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.inspectModelCalls
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceSummaryToolTest {
    @get:Rule val directory = TemporaryFolder()

    private fun file() = File(directory.newFolder(), "workspace-summaries.json")

    @Test fun ws01UpdatesOnlyThisWorkspaceWithTextAndTime() {
        val target = file()
        val summaries = WorkspaceSummaries(target)
        summaries.replace("other", "别的工作区", 11L)
        val tool = WorkspaceSummaryTool(summaries, "lab") { 1234L }

        tool.execute("""{"text":"实验室的财务和毕设材料"}""")

        val document = JSONObject(target.readText())
        assertEquals("实验室的财务和毕设材料", document.getJSONObject("lab").getString("text"))
        assertEquals(1234L, document.getJSONObject("lab").getLong("at"))
        assertEquals("别的工作区", document.getJSONObject("other").getString("text"))
        assertEquals(11L, document.getJSONObject("other").getLong("at"))
    }

    @Test fun ws02RejectsBlankLongAndControlTextWithoutChangingTheFile() {
        val target = file()
        val summaries = WorkspaceSummaries(target)
        summaries.replace("lab", "旧摘要", 1L)
        val tool = WorkspaceSummaryTool(summaries, "lab") { 2L }
        val before = target.readBytes()

        val cases = listOf("   " to "为空", "字".repeat(201) to "200", "第一行\n第二行" to "控制字符")
        for ((text, rule) in cases) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                tool.execute(JSONObject().put("text", text).toString())
            }
            assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains(rule))
            assertTrue("a rejected update must leave the file byte-for-byte unchanged",
                before.contentEquals(target.readBytes()))
        }
    }

    @Test fun ws02CountsCodePointsRatherThanUtf16Units() {
        val summaries = WorkspaceSummaries(file())
        val tool = WorkspaceSummaryTool(summaries, "lab") { 1L }
        val exactly = "🔬".repeat(200)

        tool.execute(JSONObject().put("text", exactly).toString())

        assertEquals(exactly, summaries.read().getValue("lab").text)
    }

    @Test fun ws04MissingAndCorruptFilesReadAsNoSummaryAndStillAcceptAnUpdate() {
        val missing = WorkspaceSummaries(File(directory.newFolder(), "workspace-summaries.json"))
        assertTrue(missing.read().isEmpty())

        val target = file()
        target.writeText("{not json")
        val corrupted = WorkspaceSummaries(target)
        assertTrue(corrupted.read().isEmpty())
        WorkspaceSummaryTool(corrupted, "lab") { 5L }.execute("""{"text":"重新开始"}""")
        assertEquals("重新开始", corrupted.read().getValue("lab").text)
        assertTrue(target.parentFile.listFiles().orEmpty().any { it.name.startsWith("workspace-summaries.json.unreadable-") })
    }

    @Test fun ws05TheToolCannotNameAnotherWorkspace() {
        val summaries = WorkspaceSummaries(file())
        val lab = WorkspaceSummaryTool(summaries, "lab") { 1L }
        val personal = WorkspaceSummaryTool(summaries, "personal") { 2L }

        assertEquals(listOf("text"), lab.spec.parameters.map { it.name })
        assertTrue(lab.spec.parameters.single().required)
        // The declaration is the contract: the central validator refuses an undeclared project argument.
        val rejected = inspectModelCalls(
            listOf(ToolCall("call-1", WorkspaceSummaryTool.NAME, """{"text":"越权","project":"personal"}""")),
            listOf(lab.spec), ToolRequirement.AUTO)
        assertEquals(1, rejected.size)
        assertTrue(summaries.read().isEmpty())

        lab.execute("""{"text":"实验室"}""")
        personal.execute("""{"text":"个人"}""")
        assertEquals("实验室", summaries.read().getValue("lab").text)
        assertEquals("个人", summaries.read().getValue("personal").text)
    }

    @Test fun ws06DescriptionsComeFromTheCatalog() {
        val tool = WorkspaceSummaryTool(WorkspaceSummaries(file()), "lab") { 1L }

        assertEquals(ModelText.text("tool/workspace_summary/description"), tool.spec.description)
        assertEquals(ModelText.text("tool/workspace_summary/param/text"),
            tool.spec.parameters.single().description)
        assertTrue("the catalog still names ${WorkspaceSummaryTool.MAX_CODE_POINTS}",
            tool.spec.description.contains(WorkspaceSummaryTool.MAX_CODE_POINTS.toString()))
    }
}
