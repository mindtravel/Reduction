package com.mindtravel.reduction.plugin.standard.chat.reply

import com.mindtravel.reduction.runtime.api.prompt.ModelText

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
        ModelText.text("tool/submit_reply/description"),
        listOf(
            ToolParam(StructuredReply.SUMMARY,
                ModelText.text("tool/submit_reply/param/summary")),
            ToolParam(StructuredReply.SPOKEN,
                ModelText.text("tool/submit_reply/param/spoken")),
            ToolParam(StructuredReply.FULL,
                ModelText.text("tool/submit_reply/param/full_reply"),
                required = false)
        )
    )

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrElse {
            throw ToolProblem("invalid_arguments", ModelText.text("tool/submit_reply/error/invalid_json", "tool" to NAME))
        }
        val keys = arguments.keys().asSequence().toSet()
        val allowed = setOf(StructuredReply.SUMMARY, StructuredReply.SPOKEN, StructuredReply.FULL)
        if (!keys.all { it in allowed } || StructuredReply.SUMMARY !in keys || StructuredReply.SPOKEN !in keys) {
            throw ToolProblem("invalid_arguments", ModelText.text("tool/submit_reply/error/required_fields",
                "tool" to NAME, "summary" to StructuredReply.SUMMARY, "spoken" to StructuredReply.SPOKEN,
                "full" to StructuredReply.FULL))
        }
        val summary = arguments.getString(StructuredReply.SUMMARY)
        val spoken = arguments.getString(StructuredReply.SPOKEN)
        val full = if (arguments.has(StructuredReply.FULL)) arguments.getString(StructuredReply.FULL) else null
        if (summary.isBlank() || spoken.isBlank()) {
            throw ToolProblem("invalid_arguments", ModelText.text("tool/submit_reply/error/required_blank",
                "summary" to StructuredReply.SUMMARY, "spoken" to StructuredReply.SPOKEN))
        }
        if (full != null && full.isBlank()) {
            throw ToolProblem("invalid_arguments", ModelText.text("tool/submit_reply/error/full_blank",
                "full" to StructuredReply.FULL))
        }
        // The model's words are stored exactly as written; nothing is cleaned or rewritten here.
        val reply = StructuredReply(summary, spoken, full)
        return ToolExecution(ModelText.text("tool/submit_reply/success"), completion = reply.toJson().toString())
    }

    override fun describe(argumentsJson: String): String = ModelText.text("tool/submit_reply/describe")

    companion object { const val NAME = "submit_reply" }
}
