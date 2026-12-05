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

/**
 * One file handed to the receiving workspace as part of a request: text the sender wrote, or a
 * file it already has, named by [path]. The host resolves a path to [bytes] before anything is sent.
 */
class RequestAttachment private constructor(val name: String, val text: String?, val path: String?, private val resolved: ByteArray?) {
    constructor(name: String, text: String) : this(name, text, null, null)

    /** The exact bytes the receiver will read. */
    val bytes: ByteArray get() = resolved ?: checkNotNull(text) { "附件 $name 的原件还没有读取" }.toByteArray(Charsets.UTF_8)
    val sha256: String get() = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The same attachment with the file its path names read in. */
    fun withFile(content: ByteArray) = RequestAttachment(name, null, path, content)

    override fun equals(other: Any?) = other is RequestAttachment && name == other.name && text == other.text && path == other.path
    override fun hashCode() = listOf(name, text, path).hashCode()
    override fun toString() = "RequestAttachment(name=$name, ${if (path != null) "path=$path" else "text"})"

    companion object {

        /**
         * Validate the model-supplied list as a whole; a violation stores and submits nothing.
         * [files] is true where the sender has files of its own to name by path.
         */
        fun parse(raw: Any?, files: Boolean = false): List<RequestAttachment> {
            if (raw == null || raw == JSONObject.NULL) return emptyList()
            val array = raw as? JSONArray
                ?: throw ToolProblem("invalid_arguments", "attachments 必须是数组")
            // How many files a piece of work hands over, and how long each is, is the work's own business.
            if (array.length() == 0) throw ToolProblem("invalid_arguments", "attachments 不能是空数组；没有附件时不要带这个参数")
            val seen = mutableSetOf<String>()
            return (0 until array.length()).map { index ->
                val item = index + 1
                val value = array.opt(index) as? JSONObject
                    ?: throw ToolProblem("invalid_arguments", "附件 $item：每项必须是对象")
                val shape = value.keySet()
                val byPath = files && shape == setOf("name", "path")
                if (shape != setOf("name", "text") && !byPath) throw ToolProblem("invalid_arguments",
                    if (files) "附件 $item：写 name 和 text（你写的正文），或 name 和 path（已有的文件），二选一"
                    else "附件 $item：只能包含 name 和 text")
                val name = value.opt("name") as? String
                    ?: throw ToolProblem("invalid_arguments", "附件 $item：name 必须是文本")
                nameProblem(name)?.let { reason ->
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：$reason")
                }
                if (!seen.add(name))
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：name 与前面的附件重复")
                if (byPath) {
                    val path = (value.opt("path") as? String)?.takeIf { it.isNotBlank() }
                        ?: throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：path 必须是文件路径")
                    return@map RequestAttachment(name, null, path, null)
                }
                val text = value.opt("text") as? String
                    ?: throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：text 必须是文本")
                if (text.isBlank())
                    throw ToolProblem("invalid_arguments", "附件 $item「${name.take(20)}」：text 不能为空")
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
    private val failOnDuplicate: Boolean = false,
    /** Reads a file the sender names by path, or refuses with the reason. Null where the sender has no files. */
    private val readFile: ((String) -> ByteArray)? = null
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
            "creating or editing cards.", listOf(project, attachmentsParam(readFile != null)))

    override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text
    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val arguments = AssistantTools.arguments(argumentsJson, setOf("project", "attachments"))
        val choice = if (!arguments.has("project") && !requireSubmitProject)
            choices.getValue(requireNotNull(defaultSubmitProject)) else workspace(arguments)
        val attachments = RequestAttachment.parse(arguments.opt("attachments"), files = readFile != null).mapIndexed { index, item ->
            val path = item.path ?: return@mapIndexed item
            val content = try { checkNotNull(readFile)(path) } catch (refused: IllegalArgumentException) {
                throw ToolProblem("invalid_arguments", "附件 ${index + 1}「${item.name.take(20)}」：${refused.message}")
            }
            item.withFile(content)
        }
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
        private fun attachmentsParam(files: Boolean) = ToolParam("attachments",
            if (files) "Files to hand to the receiving workspace with this request. Each item is a name plus either text you " +
                "wrote, or the path of a file you already have (in the workspace folder or your draft directory), which " +
                "is delivered as it is, whatever its type or size. Send what the receiver needs; a file that stays where it is " +
                "can simply be named in what you write."
            else "Files to hand to the receiving workspace with this request. Each item needs a one-segment name and its complete text.",
            required = false, jsonType = JsonType.Array, items = JsonType.Object, fields = listOfNotNull(
                ToolParam("name", "One path segment: no / or \\, 1..120 characters.", required = true),
                ToolParam("text", "The complete, non-blank text.", required = !files),
                if (files) ToolParam("path", "An existing file to deliver unchanged, instead of text.", required = false) else null))
    }
}
