package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.tool.registry.CapabilityProfile
import com.mindtravel.reduction.runtime.tool.registry.CapabilityProfiler
import com.mindtravel.reduction.runtime.tool.registry.CapabilityRisk
import com.mindtravel.reduction.runtime.tool.registry.ConfirmationGate
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ToolRegistryTest {

    private class Echo : ChatTool {
        override val spec = ToolSpec("echo", "repeats", "text", "what to repeat")
        override fun execute(argumentsJson: String) = argumentsJson
        override fun describe(argumentsJson: String) = "重复一句话"
    }

    @Test
    fun duplicateToolNamesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { ToolRegistry(listOf(Echo(), Echo())) }
    }

    @Test
    fun everyToolAsksForASummaryFirst() {
        val spec = ToolRegistry(listOf(Echo())).specs().single()
        assertEquals(listOf("summary", "text"), spec.parameters.map { it.name })
        assertTrue(spec.parameters.first().required)
    }

    @Test
    fun theSummaryIsTheAssistantsOwnLine() {
        val tools = ToolRegistry(listOf(Echo()))
        assertEquals("查一下明天的天气", tools.summary("echo", """{"summary":" 查一下明天的天气 \n第二行","text":"x"}"""))
    }

    @Test
    fun aMissingSummaryFallsBackToTheToolsOwnWords() {
        val tools = ToolRegistry(listOf(Echo()))
        assertEquals("重复一句话", tools.summary("echo", """{"text":"x"}"""))
        assertEquals("重复一句话", tools.summary("echo", """{"summary":"  ","text":"x"}"""))
        assertEquals("重复一句话", tools.summary("echo", "not json"))
        assertEquals("nobody", tools.summary("nobody", "{}"))
    }

    @Test
    fun aLongSummaryIsCutToOneShortLine() {
        val tools = ToolRegistry(listOf(Echo()))
        val line = tools.summary("echo", """{"summary":"${"很".repeat(90)}"}""")
        assertEquals(41, line.length)
        assertTrue(line.endsWith("…"))
    }

    @Test
    fun theRegistryUsesTheSharedConfirmationGateForIrreversibleTools() {
        val registry = ToolRegistry(
            listOf(Echo()),
            confirmation = ConfirmationGate { _, _ -> false },
            profile = CapabilityProfiler { CapabilityProfile(risk = CapabilityRisk.IRREVERSIBLE) }
        )
        val result = registry.executeWithOutcome("echo", """{"text":"x"}""")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("denied", result.errorCode)
    }

    @Test
    fun theRegistryUnknownToolStillReturnsTheSameFailure() {
        val result = ToolRegistry(listOf(Echo())).executeWithOutcome("missing", "{}")
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("unknown_tool", result.errorCode)
        assertEquals("未知工具：missing", result.text)
    }

}
