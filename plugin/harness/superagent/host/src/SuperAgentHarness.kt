package com.mindtravel.reduction.plugin.harness.superagent.host

import com.mindtravel.reduction.plugin.harness.shared.TaskAnswerDelivery
import com.mindtravel.reduction.plugin.harness.shared.QuestionPresentation
import com.mindtravel.reduction.plugin.harness.shared.QuestionStore

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.workflow.TaskHarness
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import org.json.JSONArray
import org.json.JSONObject

class SuperAgentHarness<R : SuperAgentWorkspaceHost>(
    private val assistantQuestions: QuestionStore,
    private val projects: () -> List<String>,
    private val activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean,
    createRuntime: () -> R,
) : TaskHarness {
    val runtime: R = createRuntime()

    private val answerDelivery = TaskAnswerDelivery(assistantQuestions, { binding ->
        (binding.origin.isEmpty() || binding.origin == activePhone()) &&
            (binding.project.isEmpty() || binding.scope == scope(binding.project))
    }, receiveAnswer)

    override fun scope(project: String) = runtime.scope(project)
    override fun workspaces() = runtime.workspaces()
    override fun read(project: String, query: String?, offset: Long) = runtime.read(project, query, offset)
    override fun change(project: String, id: String, action: String, expectedScope: String?, authority: WorkspaceAuthorization?) =
        runtime.change(project, id, action, expectedScope, authority)
    override fun panel(request: WorkspacePanelRequest, authority: WorkspaceAuthorization?) = runtime.panel(request, authority)
    override fun openFolder(project: String) = runtime.openFolder(project)

    override fun questions(): JSONArray = JSONArray().apply {
        fun append(project: String, scope: String) {
            for (question in assistantQuestions.pending(project, scope, recipient = "super")) {
                QuestionPresentation.chat(question)
                put(question)
            }
        }
        append("", "")
        for (project in projects()) scope(project).takeIf(String::isNotEmpty)?.let { append(project, it) }
        for (question in runtime.attentionQuestions()) put(question)
    }

    override fun ask(project: String, turn: String, prompt: String, choices: List<String>, subjectContext: String): JSONObject {
        require(prompt.isNotBlank() && prompt.length <= 500 && choices.size <= 6 && choices.all { it.length in 1..120 })
        val scope = questionScope(project)
        val options = JSONArray(choices)
        val version = key("assistant-question-v1", project, scope, turn, prompt, options.toString())
        assistantQuestions.save(version, project, scope, prompt, options, "super",
            QuestionPresentation.origin(subjectContext.take(1000)))
        return JSONObject().put("project", project).put("order", version).put("version", version)
    }

    override fun answer(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject {
        if (args.getString("version").startsWith("attention-")) return runtime.answerAttention(args, origin, authority)
        fun perform() = answerAssistantQuestion(args, origin)
        return if (authority == null) perform() else authority.withCurrent(::perform)
    }

    private fun answerAssistantQuestion(args: JSONObject, origin: String): JSONObject {
        val project = args.getString("project")
        val version = args.getString("version")
        val order = args.getString("order")
        val decision = args.getString("decision")
        val note = args.getString("note").trim()
        require(decision in setOf("input", "archive") && note.length <= 2000)
        val scope = questionScope(project)
        require(order == version) { "问题已变化，请重新打开" }
        val archive = decision == "archive"
        if (archive) require(note.isEmpty()) else require(note.isNotBlank()) { "请填写回复" }
        val binding = QuestionStore.AnswerBinding(project, scope, origin)
        assistantQuestions.decide(version, binding, archive, note,
            args.optString("questionText").takeIf { args.has("questionText") })?.let(answerDelivery::deliver)
        return JSONObject().put("ok", true)
    }

    private fun questionScope(project: String) = if (project.isEmpty()) "" else scope(project).also { require(it.isNotEmpty()) }
    override fun answerSource(version: String) = assistantQuestions.answerBinding(version)?.origin?.takeIf(String::isNotBlank)
    override fun answerAuthorization(version: String): () -> Boolean {
        val binding = assistantQuestions.answerBinding(version)
        return { binding != null && answerDelivery.isAuthorized(binding) }
    }
    override fun deliverQueuedAnswers() = answerDelivery.deliverAll()

    override fun pending(source: String) = runtime.pending(source)
    override fun acknowledge(source: String, id: String, receipt: JSONObject?) = runtime.acknowledge(source, id, receipt)
    override fun refresh() = runtime.refresh()
    override fun wake() = runtime.wake()
    override fun close() = runtime.close()
}
