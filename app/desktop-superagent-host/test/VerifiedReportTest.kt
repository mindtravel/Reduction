package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopsuperagent.superagent.ReportDeliverables
import com.mindtravel.reduction.app.desktopsuperagent.superagent.VerifiedReportTools
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** docs/plugin/harness/superagent-delivery.md, "说做完了，东西就得在": DV01-DV07. */
class VerifiedReportTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun workspace(name: String, folder: File, writable: Boolean = true) =
        ReportDeliverables.Location.Workspace(name, WorkspaceAccess(folder.path,
            if (writable) WorkspacePermission.WRITE else WorkspacePermission.READ, emptyList()))

    private fun draft(folder: File, writable: Boolean = true) =
        ReportDeliverables.Location.Draft(WorkspaceAccess(folder.path,
            if (writable) WorkspacePermission.WRITE else WorkspacePermission.READ, emptyList()))

    private class Engine : HarnessTools {
        val received = mutableListOf<JSONObject>()
        override fun declarations() = listOf(ToolSpec.fromDeclaration(JSONObject().put("type", "function").put("function",
            JSONObject().put("name", "orchestrator_report").put("description", "Report.").put("parameters", JSONObject()
                .put("type", "object").put("additionalProperties", false).put("required", JSONArray(listOf("state", "summary")))
                .put("properties", JSONObject().put("state", JSONObject().put("type", "string"))
                    .put("summary", JSONObject().put("type", "string")))))))
        override fun prepare(calls: List<ToolCall>) = calls.forEach { require(!JSONObject(it.arguments).has("deliverables")) }
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
            received += JSONObject(call.arguments)
            return HarnessToolResult("""{"reported":true}""", true)
        }
    }

    private inner class Fixture(writable: Boolean = true, cards: Set<String> = emptySet()) {
        val folder: File = temporary.newFolder()
        val draft: File = temporary.newFolder()
        val engine = Engine()
        val tools = VerifiedReportTools(engine, ReportDeliverables({ workspace("工作区", folder, writable) }, draft, { name -> name.takeIf(cards::contains) }))
        fun report(state: String, vararg items: Pair<String, String>, declare: Boolean = true): HarnessToolResult {
            val arguments = JSONObject().put("state", state).put("summary", "做完了")
            if (declare) arguments.put("deliverables", JSONArray(items.map { JSONObject().put("kind", it.first).put("name", it.second) }))
            val call = ToolCall("call", "orchestrator_report", arguments.toString())
            tools.prepare(listOf(call))
            return tools.execute(call, "execution", "request")
        }
        fun refused(result: HarnessToolResult, vararg words: String) {
            assertFalse(result.text, result.succeeded)
            for (word in words) assertTrue(result.text, word in result.text)
            assertTrue("a refused report must not reach the engine", engine.received.isEmpty())
        }
    }

    @Test fun dv01AFileACardAndTheirListingReachTheReport() {
        val f = Fixture(cards = setOf("调研/Orca"))
        File(f.folder, "out").mkdirs(); File(f.folder, "out/报告.md").writeText("# 报告")
        val result = f.report("ready", "file" to "out/报告.md", "card" to "调研/Orca")
        assertTrue(result.text, result.succeeded)
        val summary = f.engine.received.single().getString("summary")
        assertTrue(summary, summary.startsWith("做完了") && ReportDeliverables.HEADING in summary)
        assertTrue(summary, "文件：out/报告.md" in summary && "卡片：「调研/Orca」" in summary)
        assertFalse(f.engine.received.single().has("deliverables"))
    }

    @Test fun dv02AFileThatIsMissingEmptyOrOutsideTheFolderRefusesTheReport() {
        val f = Fixture()
        f.refused(f.report("ready", "file" to "报告.md"), "交付物 1", "没有这个文件", "报告没有提交")
        File(f.folder, "空.md").writeText("")
        f.refused(f.report("ready", "file" to "空.md"), "空的")
        File(f.draft, "草稿.md").writeText("只在草稿目录")
        f.refused(f.report("ready", "file" to "../" + f.draft.name + "/草稿.md"), "相对路径")
        f.refused(f.report("ready", "file" to File(f.draft, "草稿.md").path), "相对路径")
    }

    @Test fun dv03ACardThatIsNotInTheLibraryRefusesTheReport() {
        val f = Fixture(cards = setOf("调研/Orca"))
        f.refused(f.report("ready", "card" to "调研/别的"), "交付物 1", "卡库里没有这张卡")
    }

    @Test fun dv04AReadOnlyWorkspaceCannotDeclareAFile() {
        val f = Fixture(writable = false)
        File(f.folder, "报告.md").writeText("已有的文件")
        f.refused(f.report("ready", "file" to "报告.md"), "工作区「工作区」只读", "attachment")
    }

    @Test fun theRefusalNamesTheWorkspaceItCheckedWithoutAnAbsolutePath() {
        val f = Fixture()
        val refused = f.report("ready", "file" to "报告.md")
        assertFalse(refused.succeeded)
        assertTrue(refused.text, "工作区「工作区」文件夹里没有这个文件" in refused.text)
        assertFalse("the refusal must not expose the workspace path", f.folder.path in refused.text)
    }

    @Test fun anUnplacedTaskChecksItsDraftAsThePrimaryWorkspaceFolder() {
        val folder = temporary.newFolder("unplaced-draft-root")
        val draft = temporary.newFolder("unplaced-draft")
        File(draft, "out.md").writeText("# draft work")
        val engine = Engine()
        val tools = VerifiedReportTools(engine, ReportDeliverables({ draft(draft) }, draft, { null }))
        val call = ToolCall("call", "orchestrator_report", JSONObject().put("state", "ready")
            .put("summary", "做完了").put("deliverables", JSONArray().put(JSONObject().put("kind", "file").put("name", "out.md"))).toString())
        val result = tools.execute(call, "execution", "request")
        assertTrue(result.text, result.succeeded)
        assertTrue(engine.received.single().getString("summary").contains("文件：out.md（工作区文件夹，12 字节）"))
        val missing = tools.execute(ToolCall("missing", "orchestrator_report", JSONObject().put("state", "ready")
            .put("summary", "做完了").put("deliverables", JSONArray().put(JSONObject().put("kind", "file").put("name", "abs.md"))).toString()),
            "execution-2", "request")
        assertFalse(missing.succeeded)
        assertTrue(missing.text, "任务草稿目录里没有这个文件" in missing.text)
        assertFalse(folder.path in missing.text)
    }

    @Test fun anUnavailableNamedWorkspaceNeverFallsBackToTheDraft() {
        val other = temporary.newFolder("available-other")
        val draftFolder = temporary.newFolder("unavailable-draft")
        File(other, "report.md").writeText("available bytes")
        File(draftFolder, "report.md").writeText("draft bytes")
        var place: ReportDeliverables.Location = ReportDeliverables.Location.Unavailable("实验室",
            "任务的工作区「实验室」已不存在或未授权，无法核对交付物")
        val engine = Engine()
        val tools = VerifiedReportTools(engine, ReportDeliverables({ place }, draftFolder, { null }))
        val call = ToolCall("call", "orchestrator_report", JSONObject().put("state", "ready")
            .put("summary", "做完了").put("deliverables", JSONArray().put(JSONObject().put("kind", "file").put("name", "report.md"))).toString())
        val refused = tools.execute(call, "execution", "request")
        assertFalse(refused.succeeded)
        assertTrue(refused.text, "任务的工作区「实验室」已不存在或未授权" in refused.text)
        assertFalse(other.path in refused.text)
        assertTrue("a refused report must not reach the engine", engine.received.isEmpty())
        // Resolution is live for each report, so a rebind to the other workspace is used next.
        place = workspace("实验室", other)
        val accepted = tools.execute(call.copy(id = "call-2"), "execution-2", "request")
        assertTrue(accepted.text, accepted.succeeded)
        assertTrue(engine.received.single().getString("summary").contains("文件：report.md"))
    }

    @Test fun dv02ALinkThatLeavesTheWorkspaceAndAnEmptyFileAreRefused() {
        val f = Fixture()
        val outside = temporary.newFile("outside-secret.md").apply { writeText("outside bytes") }
        Files.createSymbolicLink(File(f.folder, "link.md").toPath(), outside.toPath())
        File(f.folder, "empty.md").writeText("")
        f.refused(f.report("ready", "file" to "link.md"), "路径必须是工作区文件夹内的相对路径")
        f.refused(f.report("ready", "file" to "empty.md"), "空的")
        f.refused(f.report("ready", "file" to "../" + outside.name), "路径必须是工作区文件夹内的相对路径")
    }

    @Test fun dv05AnAttachmentIsVerifiedAndListedByNameAndSizeWithoutInliningIt() {
        val f = Fixture(writable = false)
        val text = "# 报告 📎\n第二行\n"
        File(f.draft, "报告.md").writeText(text)
        assertTrue(f.report("ready", "attachment" to "报告.md").succeeded)
        val summary = f.engine.received.single().getString("summary")
        val size = text.toByteArray(Charsets.UTF_8).size
        assertTrue(summary, "- 附件：报告.md（草稿目录，$size 字节）" in summary)
        assertFalse("an attachment is not inlined into the summary", text in summary)
        val other = Fixture(writable = false)
        other.refused(other.report("ready", "attachment" to "没有.md"), "草稿目录里没有这个文件")
        File(other.draft, "图.bin").writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))
        assertTrue("a binary attachment is a file like any other", other.report("ready", "attachment" to "图.bin").succeeded)
    }

    @Test fun dv11ABinaryAttachmentOfSeveralMegabytesIsVerifiedByItsDigest() {
        val f = Fixture(writable = false)
        val bytes = ByteArray(3 * 1024 * 1024) { index -> (index * 31).toByte() }
        File(f.draft, "大文件.bin").writeBytes(bytes)
        val verified = ReportDeliverables({ workspace("工作区", f.folder, writable = false) }, f.draft,
            { null }).verify(JSONArray(listOf(JSONObject().put("kind", "attachment").put("name", "大文件.bin"))))
        assertEquals("大文件.bin", verified.single().name)
        assertEquals(bytes.size.toLong(), verified.single().size)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(digest, verified.single().sha256)
        assertTrue(f.report("ready", "attachment" to "大文件.bin").succeeded)
        assertFalse("the report does not inline several megabytes", "全文" in f.engine.received.single().getString("summary"))
    }

    @Test fun dv06AnEmptyListFinishesAsATextAnswer() {
        val f = Fixture()
        assertTrue(f.report("ready").succeeded)
        assertEquals("做完了", f.engine.received.single().getString("summary"))
    }

    @Test fun dv07FinishingWithoutAListIsRefusedAndOtherStatesNeedNone() {
        val f = Fixture()
        f.refused(f.report("ready", declare = false), "deliverables")
        assertTrue(f.report("progress", declare = false).succeeded)
        assertEquals("做完了", f.engine.received.single().getString("summary"))
    }

    @Test fun theModelIsShownTheListAsAParameterOfTheReport() {
        val declared = Fixture().tools.declarations().single().toJson().getJSONObject("function")
        val items = declared.getJSONObject("parameters").getJSONObject("properties").getJSONObject("deliverables").getJSONObject("items")
        assertEquals(listOf("file", "card", "attachment"), items.getJSONObject("properties").getJSONObject("kind").getJSONArray("enum").toList())
        assertEquals(setOf("state", "summary"), declared.getJSONObject("parameters").getJSONArray("required").toSet())
    }
}
