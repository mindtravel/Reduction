package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone speaks the v2 send_request with both `{name,text}` and `{name,ref}` (BF01, BF02, BF05). */
class PhoneHandoverRefShapeTest {
    private fun referenceAttachment(includeRef: Boolean = true) = JSONObject().put("type", "array").put("items", JSONObject()
        .put("type", "object")
        .put("properties", JSONObject().put("name", JSONObject().put("type", "string"))
            .put("text", JSONObject().put("type", "string"))
            .apply { if (includeRef) put("ref", JSONObject().put("type", "string")) })
        .put("required", JSONArray().put("name")))

    private fun declaration(includeRef: Boolean = true) = JSONObject().put("type", "function")
        .put("name", WorkspaceAssistantProtocol.SEND_REQUEST).put("description", "request")
        .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
            .put("project", JSONObject().put("type", "string").put("enum", JSONArray().put("lab")))
            .put("brief", JSONObject().put("type", "string"))
            .put("attachments", referenceAttachment(includeRef)))
            .put("required", JSONArray().put("project").put("brief")))

    private fun tool(forwarded: JSONArray = JSONArray()) = PhoneAssistantTool(
        declaration(), WorkspaceAssistantProtocol.PROTOCOL, {}, { forwarded.put(it); ToolExecution("{}") })

    @Test fun theReferenceFormIsPartOfTheDeclaredV2Shape() {
        PhoneAssistantTool(declaration(), WorkspaceAssistantProtocol.PROTOCOL, {}, { ToolExecution("{}") })
        val withoutRef = runCatching {
            PhoneAssistantTool(declaration(includeRef = false), WorkspaceAssistantProtocol.PROTOCOL, {}, { ToolExecution("{}") })
        }.exceptionOrNull()
        assertTrue("$withoutRef", withoutRef is IllegalArgumentException)
        assertEquals(setOf("name", "text", "ref"), WorkspaceAssistantProtocol.attachmentFields)
        assertEquals(setOf("name"), WorkspaceAssistantProtocol.attachmentRequired)
    }

    @Test fun aNamedReferenceReachesTheDesktopAndIsNeverTracedAsText() {
        val forwarded = JSONArray()
        tool(forwarded).executeWithOutcome(JSONObject()
            .put("project", "lab").put("brief", "把用户交来的文件整理成完整说明。")
            .put("attachments", JSONArray().put(JSONObject().put("name", "交接.md").put("ref", "attachment-1")))
            .toString())
        val item = forwarded.getJSONObject(0).getJSONArray("attachments").getJSONObject(0)
        assertEquals("attachment-1", item.getString("ref"))
        assertTrue(!item.has("text"))
    }

    @Test fun exactlyOneOfTextOrRefIsAcceptedAndAnEmptyOrMixedItemIsRefused() {
        val tool = tool()
        for (arguments in listOf(
            JSONObject().put("project", "lab").put("brief", "把用户交来的文件整理成完整说明。")
                .put("attachments", JSONArray().put(JSONObject().put("name", "空.md"))),
            JSONObject().put("project", "lab").put("brief", "把用户交来的文件整理成完整说明。")
                .put("attachments", JSONArray().put(JSONObject().put("name", "空.md").put("ref", ""))),
            JSONObject().put("project", "lab").put("brief", "把用户交来的文件整理成完整说明。")
                .put("attachments", JSONArray().put(JSONObject().put("name", "两样.md").put("text", "正文").put("ref", "attachment-1")))
        )) {
            assertTrue(arguments.toString(), runCatching { tool.executeWithOutcome(arguments.toString()) }.isFailure)
        }
    }
}
