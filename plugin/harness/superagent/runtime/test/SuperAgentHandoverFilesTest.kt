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
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestReference
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.SendRequestTool
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/plugin/harness/assistant-live-conversation.md 「交付带哪些文件」: BF01, BF02, BF04, BF05, BF06. */
class SuperAgentHandoverFilesTest {
    private val reference = AssistantMessageRef("library", "assistant-main", "message")
    private val personal = AssistantWorkspaceChoice("personal", AssistantWorkspaceRef("personal", "binding-1"), "卡片都在这里")
    private val brief = "把用户这次交来的文件整理成一份完整说明，写明结论和引用来源。"

    private class Recorder(val receipt: AssistantIngressReceipt) : AssistantToolsHost {
        var attachments: List<RequestAttachment> = emptyList()
        var submissions = 0
        override fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
                            attachments: List<RequestAttachment>): AssistantSubmission {
            submissions++
            this.attachments = attachments
            return AssistantSubmission(receipt, false)
        }
        override fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject = error("no read")
    }

    private fun receipt() = AssistantIngressReceipt(personal.workspace, AssistantIngress.triggerId(reference),
        AssistantIngress.thread(reference), AssistantReceiveResult.stored)

    private fun assistant(read: (String) -> RequestReference) =
        AssistantTools(reference, listOf(personal), Recorder(receipt()), readReference = read)

    @Test fun bf01AUserFileNamedByItsManifestIdIsCarriedAsThatMessageAttachment() {
        val bytes = "用户发来的报告".toByteArray()
        val seen = mutableListOf<String>()
        val host = Recorder(receipt())
        val tool = AssistantTools(reference, listOf(personal), host, readReference = { ref ->
            seen += ref
            RequestReference(bytes, ref)
        }).tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
        val result = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", brief)
            .put("attachments", JSONArray().put(JSONObject().put("name", "交接.md").put("ref", "attachment-1"))).toString())
        assertEquals(result.text, 1, host.submissions)
        assertEquals(listOf("attachment-1"), seen)
        val sent = host.attachments.single()
        assertEquals("交接.md", sent.name)
        assertEquals("attachment-1", sent.original)
        assertTrue(sent.bytes.contentEquals(bytes))
    }

    @Test fun bf02ACardAttachmentNamedByItsMediaIdIsDeliveredFromTheLibrary() {
        val bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46)
        val host = Recorder(receipt())
        val tool = AssistantTools(reference, listOf(personal), host, readReference = { ref ->
            require(ref == "media:card-att-9") { "没有这个附件：$ref" }
            RequestReference(bytes, null)
        }).tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
        val result = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", brief)
            .put("attachments", JSONArray().put(JSONObject().put("name", "卡里.pdf").put("ref", "media:card-att-9"))).toString())
        assertEquals(result.text, 1, host.submissions)
        val sent = host.attachments.single()
        assertEquals("卡里.pdf", sent.name)
        assertNull(sent.original)
        assertTrue(sent.bytes.contentEquals(bytes))
    }

    @Test fun bf04NothingNamedSendsNothingFromTheUserMessage() {
        val host = Recorder(receipt())
        val tool = AssistantTools(reference, listOf(personal), host, readReference = { error("no reference should be read") })
            .tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
        val result = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", brief).toString())
        assertEquals(result.text, 1, host.submissions)
        assertTrue(host.attachments.isEmpty())
    }

    @Test fun bf05AReferenceTheAssistantCannotReadIsRefusedBeforeTheHostIsCalled() {
        val host = Recorder(receipt())
        val tool = AssistantTools(reference, listOf(personal), host, readReference = { ref ->
            throw IllegalArgumentException("助手读不到这个文件：它不在个人库里；还在工作区内部的文件要向那个工作区要")
        }).tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
        val failure = runCatching { tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", brief)
            .put("attachments", JSONArray().put(JSONObject().put("name", "内部.txt").put("ref", "workspace-internal"))).toString()) }
            .exceptionOrNull()
        assertTrue("$failure", failure is ToolProblem && failure.code == "invalid_arguments")
        assertTrue(failure!!.message.orEmpty().contains("附件 1"))
        assertTrue(failure.message.orEmpty().contains("读不到"))
        assertEquals(0, host.submissions)
    }

    @Test fun bf07ADeliverableReferenceObjectIsAcceptedAndPassedToTheHostResolver() {
        val lab = AssistantWorkspaceRef("lab", "binding-lab")
        val deliverable = WorkspaceResultRef("superagent", lab, "ticket/t/deliverable/1")
        val seen = mutableListOf<String>()
        val host = Recorder(receipt())
        val tool = AssistantTools(reference, listOf(personal), host, readReference = { ref ->
            seen += ref
            RequestReference("delivered bytes".toByteArray(), null)
        }).tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
        val result = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", brief)
            .put("attachments", JSONArray().put(JSONObject().put("name", "交接.txt").put("ref", deliverable.toJson()))).toString())
        assertEquals(result.text, 1, host.submissions)
        assertEquals(deliverable, WorkspaceResultRef.fromJson(JSONObject(seen.single())))
        assertEquals("delivered bytes", host.attachments.single().bytes.toString(Charsets.UTF_8))
    }

    @Test fun bf06TextTheAssistantWritesItselfStillTravels() {
        val host = Recorder(receipt())
        val tool = SendRequestTool(reference, listOf(personal), host, references = true)
        val result = tool.executeWithOutcome(JSONObject().put("project", "personal").put("brief", brief)
            .put("attachments", JSONArray().put(JSONObject().put("name", "说明.md").put("text", "正文"))).toString())
        assertEquals(result.text, 1, host.submissions)
        assertEquals("正文", host.attachments.single().text)
        assertNull(host.attachments.single().ref)
    }

    @Test fun theAssistantDeclarationOffersTheReferenceFormWithOnlyTheNameRequired() {
        val attachments = assistant { RequestReference(ByteArray(0)) }.tools
            .single { it.spec.name == AssistantTools.SEND_REQUEST }
            .spec.parameters.single { it.name == "attachments" }
        assertEquals(listOf("name", "text", "ref"), attachments.fields.map { it.name })
        assertEquals(listOf("name"), attachments.fields.filter { it.required }.map { it.name })
        assertTrue(attachments.description.contains("ref"))
    }
}
