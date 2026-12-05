package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantSubmission
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantTools
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantToolsHost
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantWorkspaceChoice
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.RequestAttachment
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.SendRequestTool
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

    private class Recorder(val receipt: AssistantIngressReceipt) : AssistantToolsHost {
        var attachments: List<RequestAttachment> = emptyList()
        var submissions = 0
        override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef,
                            attachments: List<RequestAttachment>): AssistantSubmission {
            submissions++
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
        assertTrue(rejects("[]").message.orEmpty().contains("1 到 8"))
        assertTrue(rejects(JSONArray((0..8).map { item("f$it", "text") }).toString()).message.orEmpty().contains("1 到 8"))
        assertTrue(rejects(JSONArray().put(item("", "text")).toString()).message.orEmpty().contains("附件 1"))
        assertTrue(rejects(JSONArray().put(item("x".repeat(121), "text")).toString()).message.orEmpty().contains("120"))
        assertTrue(rejects(JSONArray().put(item(".", "text")).toString()).message.orEmpty().contains(". 或 .."))
        assertTrue(rejects(JSONArray().put(item("..", "text")).toString()).message.orEmpty().contains(". 或 .."))
        assertTrue(rejects(JSONArray().put(item("a/b", "text")).toString()).message.orEmpty().contains("/"))
        assertTrue(rejects(JSONArray().put(item("a\\b", "text")).toString()).message.orEmpty().contains("\\"))
        assertTrue(rejects(JSONArray().put(item("a\u0001b", "text")).toString()).message.orEmpty().contains("控制字符"))
        assertTrue(rejects(JSONArray().put(item("same", "one")).put(item("same", "two")).toString()).message.orEmpty().contains("重复"))
        assertTrue(rejects(JSONArray().put(item("f", "   ")).toString()).message.orEmpty().contains("不能为空"))
        assertTrue(rejects(JSONArray().put(item("f", "x".repeat(RequestAttachment.MAX_TEXT + 1))).toString()).message.orEmpty().contains("400000"))
        assertTrue(rejects(JSONArray().put(JSONObject().put("name", "f").put("text", "t").put("extra", "x")).toString()).message.orEmpty().contains("name 和 text"))
        assertTrue(rejects(JSONArray().put("not an object").toString()).message.orEmpty().contains("对象"))
    }

    @Test fun eightItemsAndTheMaximumTextAreAccepted() {
        val accepted = RequestAttachment.parse(JSONArray((1..8).map { item("file-$it.txt", "正文 $it") }))
        assertEquals(8, accepted.size)
        assertEquals(64, accepted.first().sha256.length)
        val maximum = RequestAttachment.parse(JSONArray().put(item("big.txt", "x".repeat(RequestAttachment.MAX_TEXT))))
        assertEquals(RequestAttachment.MAX_TEXT, maximum.single().text.length)
    }

    @Test fun assistantAndWorkspaceUseTheSameDeclarationApartFromTheListedProjects() {
        val host = Recorder(receipt(lab.workspace, AssistantReceiveResult.stored))
        val assistant = AssistantTools(reference, listOf(lab, personal), host).tools
            .single { it.spec.name == AssistantTools.SEND_REQUEST }
        val workspace = SendRequestTool(reference, listOf(personal), host)

        assertEquals(assistant.spec.parameters.map { it.name }, workspace.spec.parameters.map { it.name })
        assertEquals(assistant.spec.description, workspace.spec.description)
        assertEquals(assistant.spec.parameters.last(), workspace.spec.parameters.last())
        assertEquals(listOf("实验室", "personal"), assistant.spec.parameters.first().choices)
        assertEquals(listOf("personal"), workspace.spec.parameters.first().choices)
    }

    @Test fun aDuplicateIsReportedAsNotSentAndCarriesTheAttachmentIdentity() {
        val host = Recorder(receipt(personal.workspace, AssistantReceiveResult.duplicate))
        val tool = SendRequestTool(reference, listOf(personal), host)
        val text = "handover-proof 正文"
        val result = tool.executeWithOutcome("""{"project":"personal","attachments":[{"name":"交接验收.txt","text":"$text"}]}""")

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
            tool.execute("""{"project":"personal","attachments":[{"name":"a/b.txt","text":"正文"}]}""")
            null
        } catch (problem: ToolProblem) { problem }
        assertNotEquals(null, failure)
        assertEquals("invalid_arguments", failure!!.code)
        assertTrue(failure.message.orEmpty().contains("附件 1"))
        assertEquals(0, host.submissions)
    }
}
