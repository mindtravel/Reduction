package com.mindtravel.reduction.runtime.api

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceHandoff
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceHandoffTest {
    @Test fun storesOnlyExplicitHandoffFields() {
        val user="请核对本周的日程，再给结论。"
        val input=JSONObject().put("intentQuote","核对本周的日程").put("acceptance","给出时间冲突").put("constraints","只读").put("topic","planning")
        val handoff=WorkspaceHandoff.from(input,user)
        assertEquals("给出时间冲突",handoff.acceptance)
        assertEquals(setOf("intentQuote","acceptance","constraints"),handoff.toJson().keys().asSequence().toSet())
        assertEquals(0,WorkspaceHandoff.from(JSONObject()).toJson().length())
    }

    @Test fun rejectsInventedQuotesAndWrongTypes() {
        assertTrue(runCatching { WorkspaceHandoff.from(JSONObject().put("intentQuote","改写日程"),"核对日程") }.isFailure)
        assertTrue(runCatching { WorkspaceHandoff.from(JSONObject().put("acceptance",false)) }.isFailure)
    }
}
