package com.mindtravel.reduction.plugin.harness.superagent.host.assistant

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import org.json.JSONObject
import org.json.JSONTokener

/** A model-visible name bound to the exact workspace mount authorized for this turn. */
data class AssistantWorkspaceChoice(
    val project: String,
    val workspace: AssistantWorkspaceRef,
    /** A human-readable summary of the workspace, supplied by the host and never read here. */
    val about: String = ""
) {
    init { require(project.isNotBlank() && project.none(Char::isISOControl)) { "Invalid project name" } }
}

/** The host must explicitly attest that it registered a result notification. */
data class AssistantSubmission(val receipt: AssistantIngressReceipt, val awaitingNotification: Boolean) {
    init {
        require(!awaitingNotification || receipt.received != AssistantReceiveResult.filtered) {
            "A filtered event cannot await a result notification"
        }
    }
}

/**
 * Both operations must recheck current workspace binding and caller grants during
 * the operation. submit re-reads the persisted user event through AssistantIngress;
 * read returns an actual, read-only runtime snapshot. A catalog is not authority.
 * Never derive source identity, original text or author from model arguments.
 */
interface AssistantToolsHost {
    fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef): AssistantSubmission
    fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject
}

/** Shared directly by local chat and the authenticated Phone tool proxy. */
typealias AssistantToolsBinding = com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding

/** Turn-bound Source, result and personal card-reading tools. Routing and lifecycle decisions stay in Engine. */
class AssistantTools(
    private val reference: AssistantMessageRef,
    workspaces: List<AssistantWorkspaceChoice>,
    private val host: AssistantToolsHost,
    cardTools: List<ChatTool> = emptyList(),
    private val defaultSubmitProject: String? = null,
    private val requireSubmitProject: Boolean = defaultSubmitProject == null
) {
    init { require(requireSubmitProject || defaultSubmitProject != null) }
    private val choices = workspaces.toList().also { entries ->
        require(entries.map { it.project }.distinct().size == entries.size) { "Duplicate project name" }
        require(entries.map { it.workspace.id }.distinct().size == entries.size) { "Duplicate workspace identity" }
    }.associateBy { it.project }
    private val workspaceLines = choices.values.joinToString("\n") { "${it.project}：${it.about}" }
    private val project = ToolParam(
        "project", workspaceLines, choices = choices.keys.toList()
    )
    private val submissionProject = defaultSubmitProject?.let { default ->
        require(choices.containsKey(default)) { "Default submission project must be authorized" }
        project.copy(required = requireSubmitProject,
            description = "Choose the workspace whose summary matches what the user is asking about. " +
                "Use an explicitly named workspace when named. Use $default when none clearly matches.\n$workspaceLines")
    } ?: project
    private val readableCardTools = cardTools
        .filter { it.spec.name in CARD_READ_NAMES }
        .sortedBy { CARD_READ_NAMES.indexOf(it.spec.name) }

    val tools: List<ChatTool> = if (choices.isEmpty()) emptyList() else listOf(
        object : ChatTool {
            override val spec = ToolSpec(SEND_REQUEST,
                "Submit this turn's original saved user message to a workspace. The host supplies the original " +
                    "text, author and attachments. stored/duplicate/filtered describe receipt only; they do not " +
                    "mean accepted, running or completed. Delegate work that needs a tool, including " +
                    "creating or editing cards.", listOf(submissionProject))
            override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val arguments = arguments(argumentsJson, setOf("project"))
                val choice = if (!arguments.has("project") && !requireSubmitProject)
                    choices.getValue(requireNotNull(defaultSubmitProject)) else workspace(arguments)
                val submitted = host.submit(choice.workspace, reference)
                val receipt = submitted.receipt
                if (receipt.workspace != choice.workspace || receipt.triggerId != AssistantIngress.triggerId(reference) ||
                    receipt.thread != AssistantIngress.thread(reference)) {
                    throw ToolProblem("invalid_host_receipt", "The host returned a receipt for another workspace or source message")
                }
                val value = envelope(choice).put("received", receipt.received.name)
                    .put("triggerId", receipt.triggerId)
                    .put("thread", JSONObject().put("source", receipt.thread.source).put("id", receipt.thread.id))
                    .put("requestReference", choice.workspace.superAgentResultRef("trigger/" + receipt.triggerId).toJson())
                return ToolExecution(jsonText(value), awaitingNotification = submitted.awaitingNotification,
                    notificationProject = choice.project.takeIf { submitted.awaitingNotification })
            }
            override fun describe(argumentsJson: String) = "Send the original message to a workspace"
        },
        object : ChatTool {
            override val spec = ToolSpec(READ_RESULT,
                "Read a workspace's committed records or follow a previously returned result.", listOf(project,
                    ToolParam("query", "Search text or a workspace resource path. Use either query or reference.", required = false),
                    ToolParam("reference", "Copy a previously returned requestReference, resultReference or nextReference.", required = false,
                        jsonType = JsonType.Object, fields = listOf(
                            ToolParam("harnessId", "The harness that owns this result."),
                            ToolParam("workspaceId", "The workspace named in the reference."),
                            ToolParam("workspaceIdentity", "The stable workspace identity in the reference."),
                            ToolParam("resource", "The resource path from the reference.")))))
            override fun execute(argumentsJson: String): String {
                val arguments = arguments(argumentsJson, setOf("project", "query", "reference"))
                val choice = workspace(arguments)
                if (arguments.has("query") && arguments.has("reference"))
                    throw ToolProblem("invalid_arguments", "Use either query or reference")
                val query = if (arguments.has("query")) string(arguments, "query") else null
                val selected = if (arguments.has("reference")) {
                    try { WorkspaceResultRef.fromJson(arguments.getJSONObject("reference")) }
                    catch (_: IllegalArgumentException) { throw ToolProblem("invalid_arguments", "Invalid workspace result reference") }
                    catch (_: org.json.JSONException) { throw ToolProblem("invalid_arguments", "Invalid workspace result reference") }
                } else null
                if (selected != null && selected.workspace != choice.workspace)
                    throw ToolProblem("invalid_arguments", "Result reference belongs to another workspace")
                return jsonText(envelope(choice).put("result", host.read(choice.workspace, query, selected)))
            }
            override fun describe(argumentsJson: String) = "Read workspace results"
        }
    ) + readableCardTools

    val binding = AssistantToolsBinding(tools, ::completeReply)

    /** The host's existing card tools own card evidence; this adapter invents no result links. */
    fun completeReply(text: String): String = text

    private fun workspace(arguments: JSONObject): AssistantWorkspaceChoice = choices[string(arguments, "project")]
        ?: throw ToolProblem("invalid_arguments", "Choose a project from the current workspace catalog")

    private fun envelope(choice: AssistantWorkspaceChoice) =
        JSONObject().put("protocol", PROTOCOL).put("project", choice.project)

    companion object {
        const val PROTOCOL = WorkspaceAssistantProtocol.PROTOCOL
        const val HARNESS_ID = "superagent"
        const val SEND_REQUEST = WorkspaceAssistantProtocol.SEND_REQUEST
        const val READ_RESULT = WorkspaceAssistantProtocol.READ_RESULT
        val CARD_READ_NAMES = listOf("search_cards", "read_card")

        private fun arguments(text: String, allowed: Set<String>): JSONObject {
            val value = try {
                val tokenizer = JSONTokener(text)
                val parsed = tokenizer.nextValue()
                require(parsed is JSONObject && tokenizer.nextClean() == '\u0000')
                parsed
            } catch (_: Exception) { throw ToolProblem("invalid_arguments", "Expected one JSON argument object") }
            if (value.keys().asSequence().any { it !in allowed })
                throw ToolProblem("invalid_arguments", "Unsupported tool argument")
            return value
        }

        private fun string(arguments: JSONObject, name: String): String =
            (arguments.opt(name) as? String)?.takeIf { it.isNotBlank() }
                ?: throw ToolProblem("invalid_arguments", "$name must be a nonempty string")
    }
}

fun AssistantWorkspaceRef.superAgentResultRef(resource: String) = WorkspaceResultRef(AssistantTools.HARNESS_ID, this, resource)
