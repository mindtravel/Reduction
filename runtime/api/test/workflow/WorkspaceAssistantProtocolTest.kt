package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The declared workspace tool shape must change together with its protocol version. */
class WorkspaceAssistantProtocolTest {
    @Test fun declaredShapeMatchesThePinnedDigest() {
        assertEquals(
            "The paired phone workspace tool shape changed. Bump WorkspaceAssistantProtocol.PROTOCOL " +
                "(currently ${WorkspaceAssistantProtocol.PROTOCOL}) and update SHAPE_DIGEST in " +
                "runtime/api/src/workflow/WorkspaceAssistantProtocol.kt, then update " +
                "docs/app/desktop-host/phone-workspace-protocol.md.",
            WorkspaceAssistantProtocol.SHAPE_DIGEST,
            WorkspaceAssistantProtocol.shapeDigest()
        )
    }

    @Test fun wellFormedTextRefAndPathAttachmentsHaveNoProblem() {
        assertNull(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray()
            .put(item("说明.md", text = "正文")), files = false, references = true))
        assertNull(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray()
            .put(item("交接.pdf", ref = "attachment-1")), files = false, references = true))
        assertNull(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray()
            .put(item("x".repeat(WorkspaceAssistantProtocol.ATTACHMENT_NAME_MAX), text = "正文"))
            .put(item("最长引用", ref = "r".repeat(WorkspaceAssistantProtocol.ATTACHMENT_REF_MAX))),
            files = false, references = true))
        assertNull(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray()
            .put(item("交付.zip", path = "out/交付.zip")), files = true, references = false))
    }

    @Test fun attachmentProblemsUseTheOneSharedWording() {
        assertEquals("attachments 不能是空数组；没有附件时不要带这个参数",
            WorkspaceAssistantProtocol.attachmentsProblem(JSONArray(), files = false, references = true))
        assertTrue(problem(item("", text = "t")).orEmpty().contains("name 不能为空"))
        assertTrue(problem(item("x".repeat(WorkspaceAssistantProtocol.ATTACHMENT_NAME_MAX + 1), text = "t"))
            .orEmpty().contains("最多 ${WorkspaceAssistantProtocol.ATTACHMENT_NAME_MAX} 个字符"))
        assertTrue(problem(item(".", text = "t")).orEmpty().contains(". 或 .."))
        assertTrue(problem(item("..", text = "t")).orEmpty().contains(". 或 .."))
        assertTrue(problem(item("a/b", text = "t")).orEmpty().contains("不能包含 / 或"))
        assertTrue(problem(item("a\\b", text = "t")).orEmpty().contains("不能包含 / 或"))
        assertTrue(problem(item("a\u0001b", text = "t")).orEmpty().contains("控制字符"))
        assertTrue(problem(item("same", text = "one"), item("same", text = "two")).orEmpty().contains("重复"))
        assertTrue(problem(item("f", text = "   ")).orEmpty().contains("text 不能为空"))
        assertTrue(problem(JSONObject().put("name", "f").put("text", 5)).orEmpty().contains("text 必须是文本"))
        assertTrue(problem(item("f", ref = "")).orEmpty().contains("ref 必须是附件 id"))
        assertTrue(problem(item("f", ref = "r".repeat(WorkspaceAssistantProtocol.ATTACHMENT_REF_MAX + 1)))
            .orEmpty().contains("ref 无效"))
        assertTrue(problem(item("f", ref = "r\u0001")).orEmpty().contains("ref 无效"))
        assertTrue(problem(JSONObject().put("name", "f").put("text", "正文").put("ref", "attachment-1"))
            .orEmpty().contains("写 name 和 text"))
        assertTrue(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray().put("not an object"), files = false, references = true)
            .orEmpty().contains("每项必须是对象"))
        assertTrue(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray().put(item("f", path = " ")), files = true, references = false)
            .orEmpty().contains("path 必须是文件路径"))
        assertTrue(problem(item("f", path = "out/f.txt")).orEmpty().contains("写 name 和 text"))
        assertTrue(WorkspaceAssistantProtocol.attachmentsProblem(JSONArray().put(item("f", path = "out/f.txt")),
            files = false, references = false).orEmpty().contains("只能包含 name 和 text"))
    }

    private fun problem(vararg items: JSONObject) =
        WorkspaceAssistantProtocol.attachmentsProblem(JSONArray(items.toList()), files = false, references = true)

    private fun item(name: String, text: String? = null, ref: String? = null, path: String? = null) =
        JSONObject().put("name", name).apply {
            text?.let { put("text", it) }
            ref?.let { put("ref", it) }
            path?.let { put("path", it) }
        }
}
