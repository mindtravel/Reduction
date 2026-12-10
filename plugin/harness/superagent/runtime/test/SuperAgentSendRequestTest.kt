package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantSubmission
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantToolsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceChoice
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestAttachment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.SendRequestTool
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one request declaration shared by the assistant and workspaces, including its attachment rules. */
class SuperAgentSendRequestTest {
    private val reference = AssistantMessageRef("library", "assistant-main", "message")
    private val lab = AssistantWorkspaceChoice("实验室", AssistantWorkspaceRef("research", "binding-1"), "财务材料")
    private val personal = AssistantWorkspaceChoice("personal", AssistantWorkspaceRef("personal", "binding-2"), "卡片都在这里")
    private val requestBrief = "把实验室的调研资料整理成一份完整报告，写明结论和引用来源。"

    private class Recorder(val receipt: AssistantIngressReceipt) : AssistantToolsHost {
        var attachments: List<RequestAttachment> = emptyList()
        var brief: String? = null
        var submissions = 0
        override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                            attachments: List<RequestAttachment>): AssistantSubmission {
            submissions++
            this.brief = brief
            this.attachments = attachments
            return AssistantSubmission(receipt, false)
        }
        override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject = error("no read")
    }

    private fun receipt(workspace: AssistantWorkspaceRef, result: AssistantReceiveResult) =
        AssistantIngressReceipt(workspace, AssistantIngress.triggerId(reference), AssistantIngress.thread(reference), result)

    private fun rejects(raw: String): ToolProblem {
        try { RequestAttachment.parse(JSONArray(raw)) } catch (failure: ToolProblem) { return failure }
        throw AssertionError("attachment list was accepted: $raw")
    }

    private fun item(name: String, text: String) =
        JSONObject().put("name", name).put("text", text)

    @Test fun attachmentRulesRefuseTheNamedItemAndReason() {
        assertTrue(rejects("[]").message.orEmpty().contains("不能是空数组"))
        assertTrue(rejects(JSONArray().put(item("", "text")).toString()).message.orEmpty().contains("附件 1"))
        assertTrue(rejects(JSONArray().put(item("x".repeat(121), "text")).toString()).message.orEmpty().contains("120"))
        assertTrue(rejects(JSONArray().put(item(".", "text")).toString()).message.orEmpty().contains(". 或 .."))
        assertTrue(rejects(JSONArray().put(item("..", "text")).toString()).message.orEmpty().contains(". 或 .."))
        assertTrue(rejects(JSONArray().put(item("a/b", "text")).toString()).message.orEmpty().contains("/"))
        assertTrue(rejects(JSONArray().put(item("a\\b", "text")).toString()).message.orEmpty().contains("\\"))
        assertTrue(rejects(JSONArray().put(item("a\u0001b", "text")).toString()).message.orEmpty().contains("控制字符"))
        assertTrue(rejects(JSONArray().put(item("same", "one")).put(item("same", "two")).toString()).message.orEmpty().contains("重复"))
        assertTrue(rejects(JSONArray().put(item("f", "   ")).toString()).message.orEmpty().contains("不能为空"))
        assertTrue(rejects(JSONArray().put(JSONObject().put("name", "f").put("text", "t").put("extra", "x")).toString()).message.orEmpty().contains("name 和 text"))
        assertTrue(rejects(JSONArray().put("not an object").toString()).message.orEmpty().contains("对象"))
    }

    /** How many files a piece of work hands over, and how long each is, is not limited. */
    @Test fun manyItemsAndALongTextAreAccepted() {
        val accepted = RequestAttachment.parse(JSONArray((1..40).map { item("file-$it.txt", "正文 $it") }))
        assertEquals(40, accepted.size)
        assertEquals(64, accepted.first().sha256.length)
        val long = RequestAttachment.parse(JSONArray().put(item("big.txt", "x".repeat(1_000_000))))
        assertEquals(1_000_000, long.single().bytes.size)
    }

    /** WD06: a sender with files of its own may name one by path; it is delivered as the bytes it holds. */
    @Test fun aWorkspaceMayNameAnExistingFileAndItsBytesAreSent() {
        val host = Recorder(receipt(personal.workspace, AssistantReceiveResult.stored))
        val binary = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0xFF.toByte())
        val tool = SendRequestTool(reference, listOf(personal), host, readFile = { path ->
            require(path == "out/交付.zip") { "没有这个文件：$path" }; binary
        })
        val fields = tool.spec.parameters.first { it.name == "attachments" }.fields.map { it.name }
        assertEquals(listOf("name", "text", "path"), fields)
        val sent = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", requestBrief).put("attachments", JSONArray()
            .put(JSONObject().put("name", "交付.zip").put("path", "out/交付.zip"))
            .put(item("说明.md", "正文"))).toString())
        assertEquals(sent.text, ToolExecution.Status.SUCCEEDED, sent.status)
        assertEquals(listOf("交付.zip", "说明.md"), host.attachments.map { it.name })
        assertTrue(host.attachments[0].bytes.contentEquals(binary))
        assertTrue(host.attachments[1].bytes.contentEquals("正文".toByteArray()))
        // A path that cannot be read names the item and the reason, and nothing is submitted.
        val before = host.attachments.size
        val refused = runCatching { tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", requestBrief).put("attachments", JSONArray()
            .put(JSONObject().put("name", "别的.zip").put("path", "missing.zip"))).toString()) }.exceptionOrNull()
        assertTrue("$refused", refused is ToolProblem && refused.message.orEmpty().let { "附件 1" in it && "没有这个文件" in it })
        assertEquals(before, host.attachments.size)
        // Where the sender has no files (the assistant, the phone) only text is accepted.
        val textOnly = SendRequestTool(reference, listOf(personal), host)
        assertEquals(listOf("name", "text"), textOnly.spec.parameters.first { it.name == "attachments" }.fields.map { it.name })
        assertTrue(runCatching { textOnly.executeWithOutcome(JSONObject().put("project", "personal").put("brief", requestBrief).put("attachments", JSONArray()
            .put(JSONObject().put("name", "a.zip").put("path", "out/交付.zip"))).toString()) }.exceptionOrNull() is ToolProblem)
    }

    @Test fun assistantAndWorkspaceUseTheSameDeclarationApartFromTheListedProjects() {
        val host = Recorder(receipt(lab.workspace, AssistantReceiveResult.stored))
        val assistant = AssistantTools(reference, listOf(lab, personal), host).tools
            .single { it.spec.name == AssistantTools.SEND_REQUEST }
        val workspace = SendRequestTool(reference, listOf(personal), host)

        assertEquals(assistant.spec.parameters.map { it.name }, workspace.spec.parameters.map { it.name })
        assertEquals(assistant.spec.description, workspace.spec.description)
        // The assistant names a file it already receives; a sender with no files of its own only writes text.
        assertEquals(listOf("name", "text", "ref"), assistant.spec.parameters.last().fields.map { it.name })
        assertEquals(listOf("name", "text"), workspace.spec.parameters.last().fields.map { it.name })
        assertEquals(listOf("实验室", "personal"), assistant.spec.parameters.first().choices)
        assertEquals(listOf("personal"), workspace.spec.parameters.first().choices)
    }

    @Test fun aDuplicateIsReportedAsNotSentAndCarriesTheAttachmentIdentity() {
        val host = Recorder(receipt(personal.workspace, AssistantReceiveResult.duplicate))
        val tool = SendRequestTool(reference, listOf(personal), host)
        val text = "handover-proof 正文"
        val result = tool.executeWithOutcome("""{"project":"personal","brief":"$requestBrief","attachments":[{"name":"交接验收.txt","text":"$text"}]}""")

        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("duplicate", result.errorCode)
        assertFalse(result.awaitingNotification)
        val value = JSONObject(result.text)
        assertEquals("duplicate", value.getString("received"))
        assertEquals("交接验收.txt", value.getJSONArray("attachments").getJSONObject(0).getString("name"))
        assertEquals(host.attachments.single().sha256, value.getJSONArray("attachments").getJSONObject(0).getString("sha256"))
        assertEquals(1, host.submissions)
    }

    @Test fun anInvalidAttachmentIsRefusedBeforeTheHostIsCalled() {
        val host = Recorder(receipt(personal.workspace, AssistantReceiveResult.stored))
        val tool = SendRequestTool(reference, listOf(personal), host)
        val failure = try {
            tool.execute("""{"project":"personal","brief":"$requestBrief","attachments":[{"name":"a/b.txt","text":"正文"}]}""")
            null
        } catch (problem: ToolProblem) { problem }
        assertNotEquals(null, failure)
        assertEquals("invalid_arguments", failure!!.code)
        assertTrue(failure.message.orEmpty().contains("附件 1"))
        assertEquals(0, host.submissions)
    }

    private fun refusal(raw: String): ToolProblem {
        val host = Recorder(receipt(personal.workspace, AssistantReceiveResult.stored))
        val tool = SendRequestTool(reference, listOf(personal), host)
        try { tool.execute(raw) } catch (problem: ToolProblem) {
            assertEquals("the brief must be refused before the host is called", 0, host.submissions)
            return problem
        }
        throw AssertionError("request was accepted: $raw")
    }

    @Test fun aMissingBriefIsRefusedBeforeTheHostIsCalledWithTheReason() {
        val failure = refusal("""{"project":"personal"}""")
        assertEquals("invalid_arguments", failure.code)
        assertTrue(failure.message.orEmpty(), "brief" in failure.message.orEmpty())
        assertTrue(failure.message.orEmpty(), "必填" in failure.message.orEmpty())
    }

    @Test fun aTenCharacterBriefIsRefused() {
        val failure = refusal("""{"project":"personal","brief":"一二三四五六七八九十"}""")
        assertEquals("invalid_arguments", failure.code)
        assertTrue(failure.message.orEmpty(), "太短" in failure.message.orEmpty())
    }

    @Test fun aShortBriefThatOnlyPointsAtTheConversationIsRefusedNamingThePhrase() {
        val failure = refusal("""{"project":"personal","brief":"就按刚才说的那几处改动把所有内容记成一张卡片"}""")
        assertEquals("invalid_arguments", failure.code)
        assertTrue(failure.message.orEmpty(), "刚才说的" in failure.message.orEmpty())
    }

    @Test fun aLongBriefThatQuotesTheConversationIsAcceptedAsWritten() {
        val quoted = "用户希望我把刚才说的报销流程整理清楚：先填写报销单，审批人由部门主任签字改为项目经理确认，" +
            "发票仍然在月底前交，超过五千元的报销还要财务复核。这是这次对话里用户亲口确认的完整做法，请据此写清楚每一项。"
        assertTrue(quoted.length >= 80)
        val host = Recorder(receipt(personal.workspace, AssistantReceiveResult.stored))
        val tool = SendRequestTool(reference, listOf(personal), host)
        val result = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", quoted).toString())
        assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
        assertEquals(quoted, host.brief)
    }
}
