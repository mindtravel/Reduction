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
    override val spec = ToolSpec(
        NAME,
        "提交本轮最终答复。speech_summary 给耳朵听，full_reply 给眼睛看；两个字段都必须填写。",
        listOf(
            ToolParam(StructuredReply.SPEECH, "给语音朗读的 1–2 句纯口语摘要；不能为空。"),
            ToolParam(StructuredReply.FULL, "给屏幕阅读的完整答复；使用 Markdown，不能为空。")
        )
    )

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrElse {
            throw ToolProblem("invalid_arguments", "submit_reply 需要 JSON 参数")
        }
        if (arguments.keySet() != setOf(StructuredReply.SPEECH, StructuredReply.FULL)) {
            throw ToolProblem("invalid_arguments", "submit_reply 必须且只能填写 speech_summary 和 full_reply")
        }
        val speech = arguments.optString(StructuredReply.SPEECH).trim()
        val full = arguments.optString(StructuredReply.FULL).trim()
        if (speech.isEmpty() || full.isEmpty()) {
            throw ToolProblem("invalid_arguments", "speech_summary 和 full_reply 都不能为空")
        }
        val reply = StructuredReply(speech, full)
        return ToolExecution("答复已提交", completion = reply.toJson().toString())
    }

    override fun describe(argumentsJson: String): String = "提交答复"

    companion object { const val NAME = "submit_reply" }
}
