package com.mindtravel.reduction.runtime.api

import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelTransportResponseTest {
    @Test fun statusHeadersAndBodySurviveWireRoundTripWithoutInterpretingBodyText() {
        val rows = mutableListOf("one", "two")
        val headers = mutableMapOf("X-Response" to rows)
        val body = "first\nDOT_HTTP=503\nlast"
        val response = ModelTransportResponse(202, headers, body)
        rows.clear(); headers.clear()
        val restored = ModelTransportResponse.fromJson(JSONObject(response.toJson().toString()))
        assertEquals(202, restored.statusCode)
        assertEquals(listOf("one", "two"), restored.headerValues("x-response"))
        assertEquals(body, restored.body)
    }
    @Test fun invalidOrOldEnvelopesAndIncompleteStatusesAreRejected() {
        for (status in listOf(0,100,199,600)) assertThrows(IllegalArgumentException::class.java) { ModelTransportResponse(status, body="") }
        val response = ModelTransportResponse(200, body="data: response").toJson()
        assertThrows(IllegalArgumentException::class.java) { ModelTransportResponse.fromJson(JSONObject(response.toString()).put("version",2)) }
        assertThrows(IllegalArgumentException::class.java) { ModelTransportResponse.fromJson(JSONObject(response.toString()).put("trailer","legacy")) }
        assertThrows(Exception::class.java) { ModelTransportResponse.fromJson(JSONObject(response.toString()).put("statusCode",200.5)) }
    }
}
