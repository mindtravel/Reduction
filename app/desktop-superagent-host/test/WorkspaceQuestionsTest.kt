package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceQuestions
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** docs/plugin/harness/assistant-live-conversation.md, "向工作区提问": AW01-AW06. */
class WorkspaceQuestionsTest {

    private fun answer(questions: WorkspaceQuestions, id: String?, text: String?): HarnessToolResult {
        val arguments = JSONObject()
        if (id != null) arguments.put("question", id)
        if (text != null) arguments.put("answer", text)
        return questions.tools.execute(
            ToolCall("answer-" + (id ?: "missing"), WorkspaceQuestions.ANSWER, arguments.toString()),
            "execution", "request")
    }

    @Test fun aw01AndAw04AnAnswerReachesTheWaitingAsker() {
        val questions = WorkspaceQuestions(2_000)
        val wording = AtomicReference<String>()
        val received = questions.ask("question-one", "下午的评审几点开始？") { text ->
            wording.set(text)
            val accepted = answer(questions, "question-one", "两点开始。")
            assertTrue(accepted.text, accepted.succeeded)
            assertEquals("Answered.", accepted.text)
        }
        assertEquals("两点开始。", received)
        assertTrue("the workspace is told the id its answer must name", wording.get().contains("question-one"))
        assertTrue("the question travels with the wording", wording.get().contains("下午的评审几点开始？"))
        assertTrue("the workspace is told the one tool to answer with",
            wording.get().contains(WorkspaceQuestions.ANSWER))
    }

    @Test fun aw05NoAnswerWithinTheInjectedLimitReturnsNull() {
        val questions = WorkspaceQuestions(80)
        val started = System.nanoTime()
        assertNull(questions.ask("unanswered", "在吗？") { })
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue("waited at least the injected limit, got ${waited}ms", waited >= 60)
    }

    @Test fun aw06ALateAnswerIsRefusedAndDoesNotAffectAnotherQuestion() {
        val questions = WorkspaceQuestions(80)
        assertNull(questions.ask("expired", "还在吗？") { })

        val late = answer(questions, "expired", "迟到的回答")
        assertFalse("nobody is waiting after the limit", late.succeeded)
        assertEquals("not_waiting", late.errorCode)

        val other = AtomicReference<String>()
        val worker = thread(name = NAME) { other.set(questions.ask("other", "另一个问题") { answer(questions, "other", "一问一答") }) }
        worker.join(2_000)
        assertFalse("a second question with another id must still complete", worker.isAlive)
        assertEquals("一问一答", other.get())
    }

    @Test fun twoQuestionsAtOnceEachGetTheirOwnAnswer() {
        val questions = WorkspaceQuestions(2_000)
        val barrier = CyclicBarrier(2)
        val answers = ConcurrentHashMap<String, String>()
        val workers = listOf("one" to "answer one", "two" to "answer two").map { (id, text) ->
            thread(name = NAME) {
                answers[id] = questions.ask(id, "question $id") {
                    barrier.await(2, TimeUnit.SECONDS)
                    answer(questions, id, text)
                }.orEmpty()
            }
        }
        workers.forEach { it.join(3_000) }
        assertTrue("both askers must finish", workers.none { it.isAlive })
        assertEquals("answer one", answers["one"])
        assertEquals("answer two", answers["two"])
    }

    @Test fun answerAssistantRefusesAMissingIdOrEmptyAnswer() {
        val questions = WorkspaceQuestions(2_000)
        for ((id, text) in listOf(
            null to "有回答但没有问题 id",
            "question-id" to null,
            "" to "有问题 id 但为空",
            "question-id" to "",
            "   " to "   ",
        )) {
            val refused = answer(questions, id, text)
            assertFalse("$id/$text must be refused", refused.succeeded)
            assertEquals("invalid_arguments", refused.errorCode)
        }
    }

    @Test fun deliverThrowingLeavesNothingWaiting() {
        val questions = WorkspaceQuestions(2_000)
        val failure = assertThrows(IllegalStateException::class.java) {
            questions.ask("unreachable", "送得到吗？") { throw IllegalStateException("workspace session is gone") }
        }
        assertEquals("workspace session is gone", failure.message)

        val late = answer(questions, "unreachable", "现在回答")
        assertFalse("a failed delivery leaves no waiter behind", late.succeeded)
        assertEquals("not_waiting", late.errorCode)
    }

    private companion object {
        const val NAME = "workspace-questions-test"
    }
}
