package com.mindtravel.reduction.plugin.harness.superagent.host.assistant

import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** One file handed to the receiving workspace as part of a request. */
data class RequestAttachment(val name: String, val text: String) {
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_ITEMS = 8
        const val MAX_TEXT = 400_000

        /** Validate the model-supplied list as a whole; a violation stores and submits nothing. */
        fun parse(raw: Any?): List<RequestAttachment> {
            if (raw == null || raw == JSONObject.NULL) return emptyList()
            val array = raw as? JSONArray
                ?: throw ToolProblem("invalid_arguments", "attachments 必须是数组")
            if (array.length() !in 1..MAX_ITEMS)
                throw ToolProblem("invalid_arguments", "attachments 需要 1 到 $MAX_ITEMS 项，实际 ${array.length()} 项")
            val seen = mutableSetOf<String>()
            return (0 until array.length()).map { index ->
                val item = index + 1
                val value = array.opt(index) as? JSONObject
                    ?: throw ToolProblem("invalid_arguments", "附件 $item：每项必须是对象")
                if (value.keySet() != setOf("name", "text"))
                    throw ToolProblem("invalid_arguments", "附件 $item：只能包含 name 和 text")
                val name = value.opt("name") as? String
                    ?: throw ToolProblem("invalid_arguments", "附件 $item：name 必须是文本")
                val text = value.opt("text") as? String
                    ?: throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：text 必须是文本")
                nameProblem(name)?.let { reason ->
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：$reason")
                }
                if (!seen.add(name))
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：name 与前面的附件重复")
                if (text.isBlank())
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：text 不能为空")
                if (text.length > MAX_TEXT)
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：text 超过 $MAX_TEXT 个字符")
                RequestAttachment(name, text)
            }
        }

        private fun nameProblem(name: String): String? = when {
            name.isEmpty() -> "name 不能为空"
            name.length > 120 -> "name 最多 120 个字符"
            name == "." || name == ".." -> "name 不能是 . 或 .."
            name.any { it == '/' || it == '\\' } -> "name 不能包含 / 或 \\"
            name.any { it.isISOControl() } -> "name 不能包含控制字符"
            else -> null
        }
    }
}

/** The one place a request is declared and dispatched, shared by the assistant and every workspace. */
class SendRequestTool(
    private val reference: AssistantMessageRef,
    workspaces: List<AssistantWorkspaceChoice>,
    private val host: AssistantToolsHost,
    private val defaultSubmitProject: String? = null,
    private val requireSubmitProject: Boolean = defaultSubmitProject == null,
    private val failOnDuplicate: Boolean = false
) : ChatTool {
    private val choices = workspaces.toList().also { entries ->
        require(entries.map { it.project }.distinct().size == entries.size) { "Duplicate project name" }
        require(entries.map { it.workspace.id }.distinct().size == entries.size) { "Duplicate workspace identity" }
    }.associateBy { it.project }
    private val workspaceLines = choices.values.joinToString("\n") { "${it.project}：${it.about}" }
    private val baseProject = ToolParam("project", workspaceLines, choices = choices.keys.toList())
    private val project = defaultSubmitProject?.let { default ->
        require(choices.containsKey(default)) { "Default submission project must be authorized" }
        baseProject.copy(required = requireSubmitProject,
            description = "Choose the workspace whose summary matches what the user is asking about. " +
                "Use an explicitly named workspace when named. Use $default when none clearly matches.\n$workspaceLines")
    } ?: baseProject

    override val spec = ToolSpec(AssistantTools.SEND_REQUEST,
        "Submit this turn's original saved user message to a workspace. The host supplies the original " +
            "text, author and attachments. stored/duplicate/filtered describe receipt only; they do not " +
            "mean accepted, running or completed. Delegate work that needs a tool, including " +
            "creating or editing cards.", listOf(project, attachmentsParam()))

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text
    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val arguments = AssistantTools.arguments(argumentsJson, setOf("project", "attachments"))
        val choice = if (!arguments.has("project") && !requireSubmitProject)
            choices.getValue(requireNotNull(defaultSubmitProject)) else workspace(arguments)
        val attachments = RequestAttachment.parse(arguments.opt("attachments"))
        val submitted = host.submit(choice.workspace, reference, attachments)
        val receipt = submitted.receipt
        if (receipt.workspace != choice.workspace || receipt.triggerId != AssistantIngress.triggerId(reference) ||
            receipt.thread != AssistantIngress.thread(reference)) {
            throw ToolProblem("invalid_host_receipt", "The host returned a receipt for another workspace or source message")
        }
        val duplicate = receipt.received == AssistantReceiveResult.duplicate
        val value = envelope(choice).put("received", receipt.received.name)
            .put("triggerId", receipt.triggerId)
            .put("thread", JSONObject().put("source", receipt.thread.source).put("id", receipt.thread.id))
            .put("requestReference", choice.workspace.superAgentResultRef("trigger/" + receipt.triggerId).toJson())
        if (attachments.isNotEmpty()) value.put("attachments", JSONArray(attachments.map {
            JSONObject().put("name", it.name).put("sha256", it.sha256)
        }))
        // A duplicate with no attachments is the ordinary device replay of one original. A workspace,
        // or a duplicate that carried attachments, is not sent again: say so plainly and register no notification.
        val refusedDuplicate = duplicate && (failOnDuplicate || attachments.isNotEmpty())
        val awaiting = submitted.awaitingNotification && !refusedDuplicate
        return ToolExecution(jsonText(value), awaitingNotification = awaiting,
            notificationProject = choice.project.takeIf { awaiting },
            status = if (refusedDuplicate) ToolExecution.Status.FAILED else ToolExecution.Status.SUCCEEDED,
            errorCode = if (refusedDuplicate) "duplicate" else null)
    }

    override fun describe(argumentsJson: String) = "Send the original message to a workspace"

    private fun workspace(arguments: JSONObject): AssistantWorkspaceChoice = choices[AssistantTools.text(arguments, "project")]
        ?: throw ToolProblem("invalid_arguments", "Choose a project from the current workspace catalog")

    private fun envelope(choice: AssistantWorkspaceChoice) =
        JSONObject().put("protocol", AssistantTools.PROTOCOL).put("project", choice.project)

    companion object {
        private fun attachmentsParam() = ToolParam("attachments",
            "Files to hand to the receiving workspace with this request. Each item needs a one-segment name and its complete text.",
            required = false, jsonType = JsonType.Array, items = JsonType.Object, fields = listOf(
                ToolParam("name", "One path segment: no / or \\, 1..120 characters.", required = true),
                ToolParam("text", "The complete, non-blank text; at most 400000 characters.", required = true)))
    }
}
