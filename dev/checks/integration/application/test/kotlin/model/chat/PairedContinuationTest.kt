package com.mindtravel.reduction.checks.application.model.chat

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.readModelContinuation
import com.mindtravel.reduction.runtime.api.model.writeModelContinuation
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.PairedApiModel
import com.mindtravel.reduction.runtime.model.PairedModelRole
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.model.toModelInput

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PairedContinuationTest {
    private val tool = ToolSpec("lookup", "Read fixture", "value", "A text value")
    private val firstCall = ToolCall("first", "lookup", "{\"value\":\"one\"}")
    private fun envelope(value: String) = writeModelContinuation(ModelContinuation(ModelBinding("deepseek", "fixture", "desktop-binding"), value))
    private fun response(call: ToolCall, finish: String, state: String) = JSONObject().put("version", 1).put("provider", "deepseek").put("model", "fixture")
        .put("finish_reason", finish).put("message", JSONObject().put("role", "assistant").put("content", "")
            .put("tool_calls", JSONArray().put(call.toJson())).put("continuation", envelope(state))).toString()

    @Test fun invalidRemoteSchemaIsEmittedWhileIncompleteFinishCannotReplacePriorOpaqueState() {
        for (fault in listOf("schema", "length")) {
            var exchanges = 0
            val gateway = PairedApiModel(PairedModelRole.ASSISTANT, "deepseek", "fixture", com.mindtravel.reduction.runtime.model.ModelCapabilities.unknown).gateway { bytes, _, _, _ ->
                val wire = JSONObject(bytes.toString(Charsets.UTF_8)).getJSONObject("inference")
                if (++exchanges == 1) response(firstCall, "tool_calls", "FIRST_OPAQUE_STATE")
                else {
                    val previous = wire.getJSONArray("messages").getJSONObject(1).getJSONObject("continuation")
                    assertEquals("FIRST_OPAQUE_STATE", readModelContinuation(previous).payload)
                    response(ToolCall("second", "lookup", if (fault == "schema") "{\"value\":17}" else "{\"value\":\"two\"}"),
                        if (fault == "length") "length" else "tool_calls", "SECOND_OPAQUE_STATE")
                }
            }
            val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "question")), listOf(tool), modelPlugin = "deepseek")
            gateway.openModelSession(request).use { session ->
                val first = mutableListOf<ChatStreamEvent>()
                session.stream(request.toModelInput(), first::add)
                assertEquals(ChatStreamEvent.Done, first.last())
                val saved = session.exportContinuation()!!
                val next = request.toModelInput().copy(messages = request.messages + ChatMessage(Role.ASSISTANT, toolCalls = listOf(firstCall)) +
                    ChatMessage(Role.TOOL, "observed result", toolCallId = firstCall.id))
                val later = mutableListOf<ChatStreamEvent>()
                val failure = runCatching { session.stream(next, later::add) }.exceptionOrNull()
                if (fault == "schema") {
                    assertNull(failure)
                    assertTrue(later.any { it is ChatStreamEvent.ToolCallDelta && it.id == "second" })
                    assertEquals(ChatStreamEvent.Done, later.last())
                    assertTrue(session.exportContinuation()!!.payload.contains("FIRST_OPAQUE_STATE"))
                } else {
                    assertTrue(failure is ModelFailure)
                    assertEquals(ModelFailureKind.INCOMPLETE, (failure as ModelFailure).kind)
                    assertEquals(saved.payload, session.exportContinuation()!!.payload)
                    assertFalse(later.contains(ChatStreamEvent.Done))
                }
                assertEquals(2, exchanges)
            }
        }
    }
}
