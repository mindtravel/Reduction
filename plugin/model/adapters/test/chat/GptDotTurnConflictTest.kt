package com.mindtravel.reduction.plugin.model.adapters.chat

import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GptDotTurnConflictTest {
    private val conflict = "Concurrent model requests for the same Codex turn"
    private val input = ModelInput(listOf(ChatMessage(Role.USER, "read fixture")), listOf(ToolSpec("read", "read", emptyList())))

    @Test fun upstreamTurnConflictIsRetryableWithoutChangingTheLease() {
        val leases = mutableListOf<String>()
        val session = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "local"), { bytes, _, _ ->
            val packet = JSONObject(bytes.toString(Charsets.UTF_8))
            leases += packet.getJSONObject("metadata").getString("dots_tool_lease")
            if (leases.size == 1) failed("dot_upstream_error") else
                ModelTransportResponse(200, body = """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ready"}]}]}}""" + "\n\n")
        })
        session.use {
            assertThrows(NetworkException::class.java) { it.stream(input) {} }
            it.stream(input) {}
        }
        assertEquals(2, leases.size)
        assertEquals(leases.first(), leases.last())
    }

    @Test fun rejectedInputWithTheSameMessageKeepsItsErrorKind() {
        val session = GptDotModelSession(ModelBinding("gpt-dot", "fixture", "local"), { bytes, _, _ ->
            if (JSONObject(bytes.toString(Charsets.UTF_8)).has("dots_release_tool_lease"))
                ModelTransportResponse(200, body = "{}") else failed("invalid_request_error")
        })
        session.use {
            val error = assertThrows(ModelFailure::class.java) { it.stream(input) {} }
            assertEquals(ModelFailureKind.INVALID_INPUT, error.kind)
        }
    }

    private fun failed(code: String): ModelTransportResponse {
        val error = JSONObject().put("code", code).put("message", conflict)
        val response = JSONObject().put("status", "failed").put("error", error)
        return ModelTransportResponse(200, body = "data: " + JSONObject().put("type", "response.failed").put("response", response) + "\n\n")
    }
}
