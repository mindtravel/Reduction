package com.mindtravel.reduction.checks.application.feature.chat.model

import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.modelBinding
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Beta 1.0.180, session f06c8f86: DeepSeek in thinking mode cannot be forced to call a tool
 * (the request carries tool_choice=auto), so it wrote a 1,600 character answer as text. The host
 * discarded it and the user saw a failure. The reply is a tool of the agent loop: leaving it out
 * is an error the model is told about, and it goes round again.
 */
class ReplyToolRetryTest {
    private val prose = "卡片布局改了三处：……（模型直接写出来的正文）"

    private class Turn(private val rounds: List<(ModelInput, (ChatStreamEvent) -> Unit) -> Unit>) {
        val inputs = mutableListOf<ModelInput>()
        val completed = mutableListOf<String>()
        val failed = mutableListOf<String>()

        private val gateway = object : ModelSessionGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("the session path is used")
            override fun openModelSession(request: ChatRequest): ModelSession = object : ModelSession {
                override val binding = modelBinding(request)
                // What DeepSeek's thinking mode negotiates: the host checks, the vendor does not force.
                override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.HOST_VALIDATED)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    inputs += input
                    rounds[inputs.size - 1](input, emit)
                }
                override fun importContinuation(value: ModelContinuation) = Unit
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() = Unit
            }
        }

        fun run() {
            val request = ChatRequest("key", "fixture", listOf(ChatMessage(Role.USER, "你看得到现在卡片布局有哪些变化")),
                emptyList(), modelPlugin = "fixture", requireTool = true)
            ChatSession(gateway, pause = {}).run(request, ToolRegistry(listOf(SubmitReplyTool())), object : ChatCallbacks {
                override fun onToken(text: String) = Unit
                override fun onToolStarted(name: String, summary: String, arguments: String) = Unit
                override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) = Unit
                override fun onCompleted(text: String) { completed += text }
                override fun onFailed(message: String) { failed += message }
            })
        }
    }

    private fun plain(text: String): (ModelInput, (ChatStreamEvent) -> Unit) -> Unit = { _, emit ->
        emit(ChatStreamEvent.Content(text)); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
    }

    private fun submit(summary: String, spoken: String, full: String?): (ModelInput, (ChatStreamEvent) -> Unit) -> Unit = { _, emit ->
        val value = JSONObject().put(StructuredReply.SUMMARY, summary).put(StructuredReply.SPOKEN, spoken)
        if (full != null) value.put(StructuredReply.FULL, full)
        val arguments = value.toString()
        emit(ChatStreamEvent.ToolCallDelta(0, "call-1", SubmitReplyTool.NAME, arguments))
        emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done)
    }

    @Test fun anAnswerWrittenAsTextIsReportedToTheModelAndDeliveredOnTheNextRound() {
        val turn = Turn(listOf(plain(prose), submit("布局改了三处。", "布局改了三处。", prose)))

        turn.run()

        assertTrue("the turn must not fail: ${turn.failed}", turn.failed.isEmpty())
        assertEquals(StructuredReply("布局改了三处。", "布局改了三处。", prose), StructuredReply.parse(turn.completed.single()))
        // The second request carries what the model wrote, then the error asking for the tool call.
        val second = turn.inputs[1].messages
        assertEquals(Role.ASSISTANT, second[second.size - 2].role)
        assertEquals(prose, second[second.size - 2].content)
        assertEquals(Role.USER, second.last().role)
        assertEquals(ChatSession.MISSING_TOOL_CALL, second.last().content)
    }

    @Test fun theModelIsAskedAgainThreeTimesAndThenTheTurnFails() {
        val third = Turn(List(3) { plain(prose) } + submit("好了。", "好了。", prose))
        third.run()
        assertEquals(4, third.inputs.size)
        assertTrue(third.failed.isEmpty())
        assertEquals(1, third.completed.size)

        val never = Turn(List(8) { plain(prose) })
        never.run()
        assertEquals(1 + ChatSession.MISSING_TOOL_RETRIES, never.inputs.size)
        assertTrue(never.completed.isEmpty())
        assertEquals(1, never.failed.size)
    }

    @Test fun anAnswerSubmittedAtOnceIsNotAskedAgain() {
        val turn = Turn(listOf(submit("好的。", "好的。", "正文。")))

        turn.run()

        assertEquals(1, turn.inputs.size)
        assertTrue(turn.failed.isEmpty())
        assertTrue(turn.inputs.single().messages.none { it.content == ChatSession.MISSING_TOOL_CALL })
    }
}
