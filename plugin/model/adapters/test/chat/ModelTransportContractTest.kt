package com.mindtravel.reduction.plugin.model.adapters.chat




import com.mindtravel.reduction.plugin.model.support.CodexModelSession
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class ModelTransportContractTest {
    private fun input(signal: CancelSignal = CancelSignal()) = ModelInput(listOf(ChatMessage(Role.USER,"fixture")), emptyList(), cancellation=signal)
    private fun completed(text: String) = "data: " + JSONObject().put("type","response.completed").put("response",JSONObject()
        .put("output",JSONArray().put(JSONObject().put("type","message").put("content",JSONArray()
            .put(JSONObject().put("type","output_text").put("text",text)))))) + "\n\n"

    @Test fun typedHttpStatusWinsOverBodyTextThatLooksLikeTheFormerTrailer() {
        val text = "literal\nDOT_HTTP=503\nkept"
        val events = mutableListOf<ChatStreamEvent>()
        CodexModelSession(ModelBinding("codex","fixture","config"),{ _,_,_ -> ModelTransportResponse(200,body=completed(text)) })
            .use { it.stream(input(),events::add) }
        assertEquals(text,events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text })
        val denied = CodexModelSession(ModelBinding("codex","fixture","config"),{ _,_,_ ->
            ModelTransportResponse(401,mapOf("X-Request-Id" to listOf("fixture")), "{\"error\":{\"message\":\"denied\"}}") })
        denied.use { assertEquals(401,assertThrows(HttpStatusException::class.java) { it.stream(input()) {} }.status) }
        val busy = CodexModelSession(ModelBinding("codex","fixture","config"),{ _,_,_ -> ModelTransportResponse(429,body="{}") })
        busy.use { assertThrows(NetworkException::class.java) { it.stream(input()) {} } }
    }
    @Test fun rawSseFragmentsDecodeInTheModelAndAreNotDuplicatedAtCompletion() {
        val text="你好，完整响应"
        val wire="data: {\"type\":\"response.output_text.delta\",\n" +
            "data: \"delta\":\"$text\"}\n\n" + completed(text)
        val events=mutableListOf<ChatStreamEvent>()
        val model=GptDotModelSession(ModelBinding("gpt-dot","fixture","config"),{ _,_,_ -> error("buffered path") },
            streamResponse={ _,signal,_,fragment ->
                for (part in wire.chunked(3)) { signal.ensureActive();fragment(part) }
                ModelTransportResponse(200,body=wire)
            })
        model.use { it.stream(input(),events::add) }
        assertEquals(text,events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text })
        assertEquals(1,events.count { it is ChatStreamEvent.Done })
    }
    @Test fun cancellationBeforeTransportAndIncompleteSseCannotReturnSuccess() {
        var calls=0
        val model=CodexModelSession(ModelBinding("codex","fixture","config"),{ _,_,_ -> calls++;ModelTransportResponse(200,body="data: {}\n\n") })
        model.use {
            assertThrows(CancellationException::class.java) { it.stream(input(CancelSignal().apply { cancel() })) {} }
            assertEquals(0,calls)
            assertEquals(ModelFailureKind.INCOMPLETE,assertThrows(ModelFailure::class.java) { it.stream(input()) {} }.kind)
        }
    }
}
