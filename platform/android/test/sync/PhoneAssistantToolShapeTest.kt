package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone accepts exactly send_request {project, brief, attachments} and refuses any other declaration. */
class PhoneAssistantToolShapeTest {
    private fun attachmentProperty() = JSONObject().put("type", "array").put("items", JSONObject()
        .put("type", "object")
        .put("properties", JSONObject().put("name", JSONObject().put("type", "string"))
            .put("text", JSONObject().put("type", "string"))
            .put("ref", JSONObject().put("type", "string")))
        .put("required", JSONArray().put("name")))

    private fun declaration(properties: JSONObject) = JSONObject().put("type", "function")
        .put("name", WorkspaceAssistantProtocol.SEND_REQUEST).put("description", "request")
        .put("parameters", JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray().put("project").put("brief")))

    private fun validProperties() = JSONObject()
        .put("project", JSONObject().put("type", "string").put("enum", JSONArray().put("lab")))
        .put("brief", JSONObject().put("type", "string"))
        .put("attachments", attachmentProperty())

    private fun rejection(declaration: JSONObject, workspaceProtocol: String = WorkspaceAssistantProtocol.PROTOCOL): String? =
        runCatching {
            PhoneAssistantTool(declaration, workspaceProtocol, {}, { ToolExecution("{}") })
        }.exceptionOrNull()?.message

    private fun rejects(declaration: JSONObject) {
        try {
            PhoneAssistantTool(declaration, WorkspaceAssistantProtocol.PROTOCOL, {}, { ToolExecution("{}") })
        } catch (_: IllegalArgumentException) { return }
        throw AssertionError("declaration was accepted: $declaration")
    }

    @Test fun pwp02OlderPhoneThanTheDeclarationIsToldToUpdate() {
        assertEquals("工作区协议不兼容，请更新配对两端",
            rejection(declaration(validProperties()), WorkspaceAssistantProtocol.PROTOCOL + "-next"))
    }

    @Test fun pwp03NewerPhoneThanTheDeclarationIsToldToUpdate() {
        assertEquals("工作区协议不兼容，请更新配对两端",
            rejection(declaration(validProperties()), WorkspaceAssistantProtocol.PROTOCOL + "-previous"))
    }

    @Test fun pwp04SameProtocolWithADifferentShapeIsRefused() {
        assertEquals("工作区工具不能接收原文、来源身份或旧任务字段",
            rejection(declaration(JSONObject().put("project", JSONObject().put("type", "string").put("enum", JSONArray().put("lab"))))))
    }

    @Test fun theNewShapeIsAcceptedAndOtherShapesAreRefused() {
        PhoneAssistantTool(declaration(validProperties()), WorkspaceAssistantProtocol.PROTOCOL, {}, { ToolExecution("{}") })
        rejects(declaration(JSONObject().put("project", JSONObject().put("type", "string").put("enum", JSONArray().put("lab")))))
        rejects(declaration(JSONObject()
            .put("project", JSONObject().put("type", "string").put("enum", JSONArray().put("lab")))
            .put("attachments", JSONObject().put("type", "array").put("items", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("name", JSONObject().put("type", "string")))
                .put("required", JSONArray().put("name"))))))
    }

    @Test fun argumentsCarryOnlyProjectAndAttachmentsAndValidateTheAttachmentList() {
        val forwarded = JSONArray()
        val tool = PhoneAssistantTool(declaration(validProperties()), WorkspaceAssistantProtocol.PROTOCOL, {}, {
            forwarded.put(it); ToolExecution("{}")
        })
        tool.executeWithOutcome("""{"project":"lab","brief":"请把交接验收的内容整理成一份完整说明，写明结论。","attachments":[{"name":"交接验收.txt","text":"正文"}]}""")
        assertEquals("lab", forwarded.getJSONObject(0).getString("project"))
        assertEquals("交接验收.txt", forwarded.getJSONObject(0).getJSONArray("attachments").getJSONObject(0).getString("name"))

        tool.executeWithOutcome("""{"project":"lab","brief":"请把交接验收的内容整理成一份完整说明，写明结论。","text":"forged"}""")
        assertEquals("lab", forwarded.getJSONObject(1).getString("project"))
        assertTrue("unknown arguments are ignored", !forwarded.getJSONObject(1).has("text"))

        for (arguments in listOf(
            """{"project":"lab"}""",
            """{"project":"lab","brief":"请把交接验收的内容整理成一份完整说明，写明结论。","attachments":[]}""",
            """{"project":"lab","brief":"请把交接验收的内容整理成一份完整说明，写明结论。","attachments":[{"name":"a/b.txt","text":"正文"}]}"""
        )) {
            assertTrue(arguments, runCatching { tool.executeWithOutcome(arguments) }.isFailure)
        }
    }
}
