package com.mindtravel.reduction.plugin.standard.chat.reply

import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.StructuredReplyTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject

/** Host-enforced terminal answer: missing or empty fields are rejected and sent back to the model. */
class SubmitReplyTool : StructuredReplyTool {
    // How to write the two fields is said here and nowhere else: the prompt names no tool.
    override val spec = ToolSpec(
        NAME,
        "提交本轮最终答复。工具调用前的过场文字不算答复。",
        listOf(
            ToolParam(StructuredReply.SPEECH,
                "给耳朵听的 1–2 句纯口语，直接说结论和需要对方判断或回答的那一件事，尽量不超过 60 字。" +
                    "不得出现 Markdown、公式、代码、链接、网址、表格、列表、括号里的技术细节，" +
                    "也不要出现“如下”“详见”这类指代正文的话。它不是 ${StructuredReply.FULL} 的截断或复述，而是正文之外的独立短句。" +
                    "正文里有值得细看的内容时，可以用一句话建议对方展开看。"),
            ToolParam(StructuredReply.FULL,
                "给眼睛看的完整答复，用 Markdown 写清依据、步骤、公式、代码、链接和细节。")
        )
    )

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrElse {
            throw ToolProblem("invalid_arguments", "$NAME 需要 JSON 参数")
        }
        if (arguments.keySet() != setOf(StructuredReply.SPEECH, StructuredReply.FULL)) {
            throw ToolProblem("invalid_arguments", "$NAME 必须且只能填写 ${StructuredReply.SPEECH} 和 ${StructuredReply.FULL}")
        }
        val speech = arguments.optString(StructuredReply.SPEECH).trim()
        val full = arguments.optString(StructuredReply.FULL).trim()
        if (speech.isEmpty() || full.isEmpty()) {
            throw ToolProblem("invalid_arguments", "${StructuredReply.SPEECH} 和 ${StructuredReply.FULL} 都不能为空")
        }
        val reply = StructuredReply(speech, full)
        return ToolExecution("答复已提交", completion = reply.toJson().toString())
    }

    override fun describe(argumentsJson: String): String = "提交答复"

    companion object { const val NAME = "submit_reply" }
}
