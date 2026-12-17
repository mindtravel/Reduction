package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.PictureSummary
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureSummariesTest {
    private class FakeSession(val captured: MutableList<ModelInput> = mutableListOf(),
                              val answer: String = "窗口里有两条消息",
                              val failure: Throwable? = null) : ModelSession {
        override val binding = ModelBinding("fixture", "fixture", "fixture")
        override fun negotiate(input: ModelInput): ModelPlan {
            if (failure != null) throw failure
            return ModelPlan(ToolEnforcement.NONE)
        }
        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
            captured += input
            input.cancellation.ensureActive()
            emit(ChatStreamEvent.Content(answer))
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        }
        override fun importContinuation(value: ModelContinuation) {}
        override fun exportContinuation(): ModelContinuation? = null
        override fun close() {}
    }

    @Test fun theSummaryRequestCarriesThePictureAndNoTools() {
        val image = ChatImage("chat.png", "image/png", "YWJj")
        val session = FakeSession()
        val summary = PictureSummary.summarize(session, image)
        assertEquals("窗口里有两条消息", summary)
        val input = session.captured.single()
        assertTrue("概括请求不带工具", input.tools.isEmpty())
        assertEquals(ToolRequirement.NONE, input.requirement)
        assertEquals(listOf(image), input.messages.flatMap { it.images })
        assertTrue(input.messages.all { it.role == Role.USER && it.toolCalls.isEmpty() })
        assertTrue("指示写在请求里", input.messages.single().content!!.contains("概括"))
        assertTrue("指示要短", input.messages.single().content!!.length <= 120)
    }

    @Test fun theSummaryIsLimitedToOneHundredTwentyCharacters() {
        val long = "画面".repeat(100)
        val session = FakeSession(answer = long)
        val summary = PictureSummary.summarize(session, ChatImage("chat.png", "image/png", "YWJj"))
        assertEquals(120, summary.codePointCount(0, summary.length))
        assertEquals(long.take(120), summary)
        assertEquals("a b", PictureSummary.limit("  a \n b  ", 120))
    }

    @Test fun theSamePictureContentHasTheSameHashAndAnUnsupportedModelFails() {
        val a = ChatImage("a.png", "image/png", "YWJj")
        val b = ChatImage("b.png", "image/jpeg", "YWJj")
        assertEquals(PictureSummary.pictureHash(a), PictureSummary.pictureHash(b))
        assertFalse(PictureSummary.pictureHash(a) == PictureSummary.pictureHash(ChatImage("a.png", "image/png", "YWJk")))
        val unsupported = FakeSession(failure = ModelFailure(ModelFailureKind.UNSUPPORTED, "当前接入无法接收图片"))
        assertThrows(ModelFailure::class.java) { PictureSummary.summarize(unsupported, a) }
    }
}
