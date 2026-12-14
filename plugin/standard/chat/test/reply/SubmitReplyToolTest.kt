package com.mindtravel.reduction.plugin.standard.chat.reply

import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubmitReplyToolTest {
    private val tool = SubmitReplyTool()

    @Test fun theDeclarationHasThreeTypedFieldsWithTheRightRequiredness() {
        val parameters = tool.spec.parameters
        assertEquals(SubmitReplyTool.NAME, tool.spec.name)
        assertEquals(listOf(StructuredReply.SUMMARY, StructuredReply.SPOKEN, StructuredReply.FULL),
            parameters.map { it.name })
        assertEquals(listOf(true, true, false), parameters.map { it.required })
        assertTrue(parameters.all { it.jsonType == JsonType.Text })
        assertTrue(parameters.all { it.choices.isEmpty() })
    }

    @Test fun allThreeFieldsBecomeTheTerminalPayloadByteForByte() {
        val summary = "结论已确认。\t"
        val spoken = "结论已经确认，等你决定。"
        val full = "## 正文\r\n\r\n\t缩进保留  \r\n[智能调货](#card=abc) 与 #card=abc\r\n`code #card=abc`\r\n"
        val result = tool.executeWithOutcome(JSONObject()
            .put(StructuredReply.SUMMARY, summary)
            .put(StructuredReply.SPOKEN, spoken)
            .put(StructuredReply.FULL, full).toString())
        assertEquals(ToolExecution.Status.SUCCEEDED, result.status)
        val reply = StructuredReply.parse(result.completion.orEmpty())!!
        assertEquals(summary, reply.summary)
        assertEquals(spoken, reply.spoken)
        assertEquals(full, reply.fullReply)
    }

    @Test fun anOmittedFullReplyIsAccepted() {
        val result = tool.executeWithOutcome(JSONObject()
            .put(StructuredReply.SUMMARY, "结论已确认。")
            .put(StructuredReply.SPOKEN, "结论已经确认。").toString())
        assertEquals(ToolExecution.Status.SUCCEEDED, result.status)
        val reply = StructuredReply.parse(result.completion.orEmpty())!!
        assertEquals("结论已确认。", reply.summary)
        assertEquals("结论已经确认。", reply.spoken)
        assertNull(reply.fullReply)
    }

    @Test fun cardLinksAndBareTargetsAreStoredExactlyAsWritten() {
        val result = tool.executeWithOutcome(JSONObject()
            .put(StructuredReply.SUMMARY, "结果见[智能调货](#card=abc)（#card=abc）。")
            .put(StructuredReply.SPOKEN, "结果在智能调货卡片里。")
            .put(StructuredReply.FULL, "结果见[智能调货](#card=abc)（#card=abc）。").toString())
        val reply = StructuredReply.parse(result.completion.orEmpty())!!
        assertEquals("结果见[智能调货](#card=abc)（#card=abc）。", reply.summary)
        assertEquals("结果在智能调货卡片里。", reply.spoken)
        assertEquals("结果见[智能调货](#card=abc)（#card=abc）。", reply.fullReply)
    }

    @Test fun blankRequiredFieldsAreRejected() {
        for (arguments in listOf(
            JSONObject().put(StructuredReply.SPOKEN, "口播").toString(),
            JSONObject().put(StructuredReply.SUMMARY, "摘要").toString(),
            JSONObject().put(StructuredReply.SUMMARY, " ").put(StructuredReply.SPOKEN, "口播").toString(),
            JSONObject().put(StructuredReply.SUMMARY, "摘要").put(StructuredReply.SPOKEN, "\t\r\n").toString()
        )) assertThrows(ToolProblem::class.java) { tool.executeWithOutcome(arguments) }
    }

    @Test fun aPresentButBlankFullReplyIsRejected() {
        assertThrows(ToolProblem::class.java) {
            tool.executeWithOutcome(JSONObject().put(StructuredReply.SUMMARY, "摘要")
                .put(StructuredReply.SPOKEN, "口播").put(StructuredReply.FULL, "  ").toString())
        }
    }

    @Test fun anUnknownKeyIsRejected() {
        assertThrows(ToolProblem::class.java) {
            tool.executeWithOutcome(JSONObject().put(StructuredReply.SUMMARY, "摘要")
                .put(StructuredReply.SPOKEN, "口播").put("speech_summary", "旧字段").toString())
        }
        assertThrows(ToolProblem::class.java) {
            tool.executeWithOutcome(JSONObject().put(StructuredReply.SUMMARY, "摘要")
                .put(StructuredReply.SPOKEN, "口播").put("extra", "不允许").toString())
        }
    }

    @Test fun nonJsonArgumentsAreRejected() {
        assertThrows(ToolProblem::class.java) { tool.executeWithOutcome("{") }
    }

    @Test fun messagesSpellTheToolAndFieldsFromTheirConstants() {
        fun problem(arguments: String) =
            assertThrows(ToolProblem::class.java) { tool.executeWithOutcome(arguments) }.message.orEmpty()
        assertTrue(problem("{").contains(SubmitReplyTool.NAME))
        assertTrue(problem("{}").contains(SubmitReplyTool.NAME))
        assertTrue(problem("{}").contains(StructuredReply.SUMMARY))
        assertTrue(problem("{}").contains(StructuredReply.SPOKEN))
        val empty = problem(JSONObject().put(StructuredReply.SUMMARY, " ").put(StructuredReply.SPOKEN, "口播").toString())
        assertTrue(empty.contains(StructuredReply.SUMMARY))
        assertTrue(empty.contains(StructuredReply.SPOKEN))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            StructuredReply(" ", "口播")
        }.message.orEmpty().contains(StructuredReply.SUMMARY))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            StructuredReply("摘要", " ")
        }.message.orEmpty().contains(StructuredReply.SPOKEN))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            StructuredReply("摘要", "口播", " ")
        }.message.orEmpty().contains(StructuredReply.FULL))
    }
}
