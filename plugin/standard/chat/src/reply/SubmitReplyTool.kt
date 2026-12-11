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
    // How to write the fields is said here and nowhere else: the prompt names no tool.
    override val spec = ToolSpec(
        NAME,
        "提交本轮最终答复。工具调用前的过场文字不算答复。",
        listOf(
            ToolParam(StructuredReply.SUMMARY,
                "给眼睛看的短结论，显示在聊天气泡里。一到两句话说出结论，可以带卡片链接、文件名和少量符号。"),
            ToolParam(StructuredReply.SPOKEN,
                "和 summary 说的是同一件事，写成能被直接念出来的口语。写 1–2 句完整的口语，不超过 60 字，说清结论，" +
                    "以及需要对方判断或回答的那一件事；没有要问的就不问。" +
                    "第一句直接说结果，不要从“已按要求”“好的”开始。" +
                    "只写念出来听得懂的内容：提到卡片、文件、文件夹时只说名字，不带链接、编号、路径和扩展名；" +
                    "公式、代码、命令、报错原文不念，改用一句话说它是什么、结果怎样；" +
                    "数字只留对方需要听到的一两个，按口语说，不念编号、哈希、版本串和时间戳；" +
                    "英文只保留对方平时就这么叫的名字，不念函数名、变量名、字段名。" +
                    "不用 Markdown 和符号排版，不用括号补充细节，不用列表和表格，不用“如下”“详见”“见下文”这类指代。" +
                    "它不是 summary 的机械截断或复述，而是同一结论的口语说法，不以省略号结尾；" +
                    "正文里有值得细看的内容时，可以用一句话建议对方展开看。"),
            ToolParam(StructuredReply.FULL,
                "给眼睛看的完整答复，用 Markdown 写清依据、步骤、公式、代码和链接。summary 已经说全时可以不填。",
                required = false)
        )
    )

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrElse {
            throw ToolProblem("invalid_arguments", "$NAME 需要 JSON 参数")
        }
        val keys = arguments.keySet()
        val allowed = setOf(StructuredReply.SUMMARY, StructuredReply.SPOKEN, StructuredReply.FULL)
        if (!keys.all { it in allowed } || StructuredReply.SUMMARY !in keys || StructuredReply.SPOKEN !in keys) {
            throw ToolProblem("invalid_arguments",
                "$NAME 必须填写 ${StructuredReply.SUMMARY} 和 ${StructuredReply.SPOKEN}，可选 ${StructuredReply.FULL}")
        }
        val summary = arguments.getString(StructuredReply.SUMMARY)
        val spoken = arguments.getString(StructuredReply.SPOKEN)
        val full = if (arguments.has(StructuredReply.FULL)) arguments.getString(StructuredReply.FULL) else null
        if (summary.isBlank() || spoken.isBlank()) {
            throw ToolProblem("invalid_arguments",
                "${StructuredReply.SUMMARY} 和 ${StructuredReply.SPOKEN} 都不能为空")
        }
        if (full != null && full.isBlank()) {
            throw ToolProblem("invalid_arguments", "${StructuredReply.FULL} 不能为空")
        }
        // The model's words are stored exactly as written; nothing is cleaned or rewritten here.
        val reply = StructuredReply(summary, spoken, full)
        return ToolExecution("答复已提交", completion = reply.toJson().toString())
    }

    override fun describe(argumentsJson: String): String = "提交答复"

    companion object { const val NAME = "submit_reply" }
}
