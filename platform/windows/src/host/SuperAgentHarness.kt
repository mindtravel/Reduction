package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.harness.delivery.TaskAnswerDelivery
import com.mindtravel.reduction.superagent.core.key
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class SuperAgentHarness(
    questionFile: File,
    private val projects: () -> List<String>,
    activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean,
    createRuntime: () -> DesktopSuperAgent,
) : TaskHarness {
    private val assistantQuestions = WorkOrders(questionFile)
    private val runtime = createRuntime()
    private val answers = TaskAnswerDelivery(
        assistantQuestions,
        authorized = { binding ->
            (binding.origin.isEmpty() || binding.origin == activePhone()) &&
                (binding.project.isEmpty() || binding.scope == scope(binding.project))
        },
        receive = receiveAnswer,
    )

    override fun bindAssistant(
        origin: ChiefDispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
        target: String, notify: Boolean, authority: PhoneWorkspaceAuthorization?,
    ) = runtime.assistant(origin, turn, access, target, notify, authority)

    override fun scope(project: String) = runtime.scope(project)
    override fun workspaces() = runtime.workspaces()
    override fun read(project: String, query: String?, offset: Long) = runtime.read(project, query, offset)
    override fun change(project: String, id: String, action: String, expectedScope: String?, authority: PhoneWorkspaceAuthorization?) =
        runtime.change(project, id, action, expectedScope, authority)
    override fun panel(request: WorkspacePanelRequest, authority: PhoneWorkspaceAuthorization?) = runtime.panel(request, authority)
    override fun openFolder(project: String) = runtime.openFolder(project)

    override fun questions(): JSONArray = JSONArray().apply {
        fun append(project: String, scope: String) {
            for (question in assistantQuestions.pendingQuestions(project, scope)) {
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
        assistantQuestions.saveQuestion(version, project, scope, prompt, options, "super",
            QuestionPresentation.origin(subjectContext.take(1000)))
        return JSONObject().put("project", project).put("order", version).put("version", version)
    }

    override fun answer(args: JSONObject, origin: String, authority: PhoneWorkspaceAuthorization?): JSONObject {
        if (args.getString("version").startsWith("attention-")) return runtime.answerAttention(args, origin, authority)
        fun perform() = answerAssistantQuestion(args, origin)
        return if (authority == null) perform() else authority.withCurrent(::perform)
    }

    @Synchronized private fun answerAssistantQuestion(args: JSONObject, origin: String): JSONObject {
        val project = args.getString("project")
        val version = args.getString("version")
        val order = args.getString("order")
        val decision = args.getString("decision")
        val note = args.optString("note").trim()
        require(decision in setOf("input", "archive") && note.length <= 2000)
        val scope = questionScope(project)
        val saved = JSONArray(listOf(project, order, decision, note)).toString()
        assistantQuestions.answer(version)?.let {
            require(it == saved) { "这一版问题已经答复" }
            deliverQueuedAnswers()
            return JSONObject().put("ok", true)
        }
        val question = assistantQuestions.pendingQuestions(project, scope).singleOrNull {
            it.getString("order") == order && it.getString("version") == version
        } ?: error("问题已变化，请重新打开")
        require(!args.has("questionText") || args.getString("questionText") == question.getString("text"))
        if (decision == "archive") {
            require(note.isEmpty())
            assistantQuestions.archive(question)
        } else {
            require(note.isNotBlank()) { "请填写回复" }
            val prompt = question.getString("text")
            val delivery = WorkOrders.AnswerDelivery(version, WorkOrders.AnswerBinding(project, scope, origin),
                "助手的问题：" + prompt + "\n用户答复：" + note + "\n请按这次答复继续对话。", note)
            assistantQuestions.markAnswered(version, saved, prompt, prompt, delivery)
            answers.deliver(delivery)
        }
        return JSONObject().put("ok", true)
    }

    private fun questionScope(project: String) = if (project.isEmpty()) "" else scope(project).also { require(it.isNotEmpty()) }
    override fun answerSource(version: String) = assistantQuestions.answerBinding(version)?.origin?.takeIf(String::isNotBlank)
    override fun answerAuthorization(version: String): () -> Boolean {
        val binding = assistantQuestions.answerBinding(version)
        return { binding != null && answers.isAuthorized(binding) }
    }
    override fun deliverQueuedAnswers() { answers.deliverAll() }

    override fun pending(source: String) = runtime.pending(source)
    override fun acknowledge(source: String, id: String, receipt: JSONObject?) = runtime.acknowledge(source, id, receipt)
    override fun refresh() = runtime.refresh()
    override fun wake() = runtime.wake()
    override fun close() = runtime.close()
}
