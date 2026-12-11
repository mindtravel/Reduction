package com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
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
 * Never derive source identity or author from model arguments. What is asked for is the brief the sender wrote.
 */
interface AssistantToolsHost {
    fun submit(workspace: AssistantWorkspaceRef, reference: AssistantMessageRef, brief: String,
               attachments: List<RequestAttachment> = emptyList()): AssistantSubmission
    fun read(workspace: AssistantWorkspaceRef, query: String?, reference: WorkspaceResultRef?): JSONObject
    /**
     * Puts a question to the workspace itself, which answers after the step it has in hand.
     * Null when it did not answer in time. Creates no request and changes no ticket.
     */
    fun ask(workspace: AssistantWorkspaceRef, question: String): String? =
        throw ToolProblem("not_available", "This workspace cannot be asked questions")
}

/** Shared directly by local chat and the authenticated Phone tool proxy. */
typealias AssistantToolsBinding = com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding

/** Turn-bound Source, result and personal card-reading tools. Routing and lifecycle decisions stay in Engine. */
class AssistantTools(
    private val reference: AssistantMessageRef,
    workspaces: List<AssistantWorkspaceChoice>,
    private val host: AssistantToolsHost,
    cardTools: List<ChatTool> = emptyList(),
    defaultSubmitProject: String? = null,
    requireSubmitProject: Boolean = defaultSubmitProject == null,
    /** Reads a file the assistant names by an attachment id or card media id, or refuses with the reason. */
    readReference: ((String) -> RequestReference)? = null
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
    private val readableCardTools = cardTools
        .filter { it.spec.name in CARD_READ_NAMES }
        .sortedBy { CARD_READ_NAMES.indexOf(it.spec.name) }

    val tools: List<ChatTool> = if (choices.isEmpty()) emptyList() else listOf(
        SendRequestTool(reference, choices.values.toList(), host, defaultSubmitProject, requireSubmitProject,
            readReference = readReference, references = true),
        object : ChatTool {
            override val spec = ToolSpec(READ_RESULT,
                "Ask a workspace what it is doing: which requests it holds, how far each has got, what it is " +
                    "waiting on, what failed and where each result is. Answers at once from the workspace's own " +
                    "records and starts no work. With only project it gives the current picture. Reading a ticket's " +
                    "result also lists its deliverables; copy a file or attachment's reference into a hand-over's ref.",
                listOf(project,
                    ToolParam("query", "Words from the request or its title, to narrow the picture; or a resource " +
                        "path a previous answer returned. Use either query or reference.", required = false),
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
                val query = if (arguments.has("query")) text(arguments, "query") else null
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
        ,
        object : ChatTool {
            override val spec = ToolSpec(ASK_WORKSPACE,
                "Ask a workspace a question it has to think about: what it makes of the work in hand, how it " +
                    "means to do it, what it needs. It answers after the step it is on, which can take a while, " +
                    "and starts no work. For what is on record (which requests, how far, where the result is) " +
                    "use $READ_RESULT, which answers at once.", listOf(project,
                    ToolParam("question", "The question, complete in itself: the workspace does not see this conversation.")))
            override fun execute(argumentsJson: String): String {
                val arguments = arguments(argumentsJson, setOf("project", "question"))
                val choice = workspace(arguments)
                val question = text(arguments, "question")
                val answer = host.ask(choice.workspace, question)
                return jsonText(envelope(choice).put("answered", answer != null)
                    .put("answer", answer ?: "The workspace is busy and did not answer in time. Ask again later, or read its records."))
            }
            override fun describe(argumentsJson: String) = "Ask a workspace"
        }
    ) + readableCardTools

    val binding = AssistantToolsBinding(tools, ::completeReply)

    /** The host's existing card tools own card evidence; this adapter invents no result links. */
    fun completeReply(text: String): String = text

    private fun workspace(arguments: JSONObject): AssistantWorkspaceChoice = choices[text(arguments, "project")]
        ?: throw ToolProblem("invalid_arguments", "Choose a project from the current workspace catalog")

    private fun envelope(choice: AssistantWorkspaceChoice) =
        JSONObject().put("protocol", PROTOCOL).put("project", choice.project)

    companion object {
        const val PROTOCOL = WorkspaceAssistantProtocol.PROTOCOL
        const val HARNESS_ID = "superagent"
        const val SEND_REQUEST = WorkspaceAssistantProtocol.SEND_REQUEST
        const val READ_RESULT = WorkspaceAssistantProtocol.READ_RESULT
        const val ASK_WORKSPACE = WorkspaceAssistantProtocol.ASK_WORKSPACE
        val CARD_READ_NAMES = listOf("search_cards", "read_card")

        internal fun arguments(text: String, allowed: Set<String>): JSONObject {
            val value = try {
                val tokenizer = JSONTokener(text)
                val parsed = tokenizer.nextValue()
                require(parsed is JSONObject && tokenizer.nextClean() == '\u0000')
                parsed
            } catch (_: Exception) { throw ToolProblem("invalid_arguments", "Expected one JSON argument object") }
            val unknown = value.keys().asSequence().filter { it !in allowed }.toList()
            if (unknown.isNotEmpty()) throw ToolProblem("invalid_arguments",
                "Unsupported argument: ${unknown.joinToString(", ")}. This tool takes only: ${allowed.joinToString(", ")}. " +
                    "The user's original message and its files are delivered by the host; do not restate them.")
            return value
        }

        internal fun text(arguments: JSONObject, name: String): String =
            (arguments.opt(name) as? String)?.takeIf { it.isNotBlank() }
                ?: throw ToolProblem("invalid_arguments", "$name must be a nonempty string")
    }
}

fun AssistantWorkspaceRef.superAgentResultRef(resource: String) = WorkspaceResultRef(AssistantTools.HARNESS_ID, this, resource)
