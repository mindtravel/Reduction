package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Questions the assistant has put to a workspace and is waiting on. A question creates no
 * request and changes no ticket: it is asked, answered or given up, and then it is gone.
 * See docs/plugin/harness/assistant-live-conversation.md, AW01–AW06.
 */
class WorkspaceQuestions(private val limitMillis: Long = LIMIT_MILLIS) {
    private val waiting = ConcurrentHashMap<String, CompletableFuture<String>>()

    /** What the workspace is shown; it carries the id its answer must name. */
    fun wording(id: String, question: String) = ModelText.text("harness/superagent-beta/workspace/answer_tool/wording",
        "id" to id, "question" to question, "answer" to ANSWER)

    /**
     * Puts [question] to a workspace through [deliver] and waits for its answer. [deliver] hands
     * the wording to the workspace's session to read before its next step; it throws when the
     * workspace cannot be reached. Returns null when no answer came in time.
     */
    fun ask(id: String, question: String, deliver: (String) -> Unit): String? {
        val answer = CompletableFuture<String>()
        check(waiting.putIfAbsent(id, answer) == null) { "Question $id is already waiting" }
        return try {
            deliver(wording(id, question))
            answer.get(limitMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        } finally {
            // Given up or answered: a later answer to this id has nobody waiting for it.
            waiting.remove(id, answer)
        }
    }

    /** True when somebody was still waiting for [id]. */
    fun answer(id: String, text: String): Boolean = waiting[id]?.complete(text) == true

    /** The one tool a workspace answers the assistant with. */
    val tools: HarnessTools = object : HarnessTools {
        private val spec = ToolSpec(ANSWER,
            ModelText.text("tool/answer_assistant/description"),
            listOf(ToolParam("question", ModelText.text("tool/answer_assistant/param/question")),
                ToolParam("answer", ModelText.text("tool/answer_assistant/param/answer"))))
        override fun declarations() = listOf(spec)
        override fun presentation(call: ToolCall) = ToolPresentation(ANSWER)
        override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
            val arguments = runCatching { JSONObject(call.arguments) }.getOrNull()
            val id = (arguments?.opt("question") as? String)?.trim().orEmpty()
            val text = (arguments?.opt("answer") as? String)?.trim().orEmpty()
            if (id.isEmpty() || text.isEmpty())
                return HarnessToolResult(ModelText.text("harness/superagent-beta/workspace/answer_tool/error/missing",
                    "answer" to ANSWER), false, "invalid_arguments")
            return if (answer(id, text)) HarnessToolResult(ModelText.text(
                "harness/superagent-beta/workspace/answer_tool/answered"), true)
            else HarnessToolResult(ModelText.text("harness/superagent-beta/workspace/answer_tool/error/not_waiting",
                "id" to id), false, "not_waiting")
        }
    }

    companion object {
        const val ANSWER = "answer_assistant"
        /** A workspace answers after the step in hand; a step is a tool call, which can take a while. */
        const val LIMIT_MILLIS = 90_000L
    }
}
