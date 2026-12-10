package com.mindtravel.reduction.plugin.standard.chat.reply

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubmitReplyToolTest {
    private val tool = SubmitReplyTool()

    @Test fun bothFieldsBecomeTheTerminalPayload() {
        val result = tool.executeWithOutcome(JSONObject()
            .put(StructuredReply.SPEECH, "结论已确认。")
            .put(StructuredReply.FULL, "完整正文。").toString())
        assertEquals(ToolExecution.Status.SUCCEEDED, result.status)
        assertEquals(StructuredReply("结论已确认。", "完整正文。"),
            StructuredReply.parse(result.completion.orEmpty()))
    }

    @Test fun aMissingOrEmptyFieldIsRejected() {
        for (arguments in listOf(
            JSONObject().put(StructuredReply.SPEECH, "只有语音").toString(),
            JSONObject().put(StructuredReply.FULL, "只有正文").toString(),
            JSONObject().put(StructuredReply.SPEECH, " ").put(StructuredReply.FULL, "正文").toString(),
            JSONObject().put(StructuredReply.SPEECH, "语音").put(StructuredReply.FULL, "").toString(),
            JSONObject().put(StructuredReply.SPEECH, "语音").put(StructuredReply.FULL, "正文")
                .put("extra", "不允许").toString()
        )) assertThrows(ToolProblem::class.java) { tool.executeWithOutcome(arguments) }
    }

    @Test fun messagesSpellTheToolAndFieldsFromTheirConstants() {
        fun problem(arguments: String) =
            assertThrows(ToolProblem::class.java) { tool.executeWithOutcome(arguments) }.message.orEmpty()
        assertTrue(problem("{").contains(SubmitReplyTool.NAME))
        assertTrue(problem("{}").contains(SubmitReplyTool.NAME))
        assertTrue(problem("{}").contains(StructuredReply.SPEECH))
        assertTrue(problem("{}").contains(StructuredReply.FULL))
        val empty = problem(JSONObject().put(StructuredReply.SPEECH, " ").put(StructuredReply.FULL, "正文").toString())
        assertTrue(empty.contains(StructuredReply.SPEECH))
        assertTrue(empty.contains(StructuredReply.FULL))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            StructuredReply(" ", "正文")
        }.message.orEmpty().contains(StructuredReply.SPEECH))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            StructuredReply("语音", " ")
        }.message.orEmpty().contains(StructuredReply.FULL))
    }
}
