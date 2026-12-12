package com.mindtravel.reduction.checks.application.model.chat

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolDeclarationTest {
    private fun declaration() = JSONObject("""
        {"type":"function","name":"lookup","description":"查找资料","strict":true,"parameters":{
          "type":"object","properties":{"query":{"anyOf":[{"type":"string","pattern":"^Q"},
            {"type":"array","minItems":1,"items":{"type":"object","properties":{"ratio":{
              "type":["number","null"],"minimum":0.25,"maximum":0.75}},"required":["ratio"],
              "additionalProperties":false}}]},"args":{"type":"object","patternProperties":{
                "^extra_":{"type":"boolean"}},"x-plugin-schema":{"source":"fixture"}}},
          "required":["query"],"additionalProperties":false}}
    """.trimIndent())

    @Test fun preservesDeepSchemaStrictnessAndCopiesBothWireRepresentations() {
        val flat = declaration()
        val nested = JSONObject().put("type","function").put("function",JSONObject(flat.toString()).apply { remove("type") })
        for (source in listOf(flat,nested)) {
            val spec = ToolSpec.fromDeclaration(source)
            assertTrue(nested.similar(spec.toJson()))
            assertTrue(flat.similar(spec.toResponsesJson()))
            // A caller may reuse an input or output object for a provider-specific change.
            spec.toJson().getJSONObject("function").getJSONObject("parameters").put("required", JSONArray())
            spec.toResponsesJson().put("strict",false)
            assertTrue(flat.similar(spec.toResponsesJson()))
        }
        val spec = ToolSpec.fromDeclaration(flat)
        flat.getJSONObject("parameters").remove("properties")
        assertTrue(declaration().similar(spec.toResponsesJson()))
    }

    @Test fun preservesOmittedEmptyAndNullFieldsAndTheBuiltinStrictDefault() {
        val possibilities = listOf(
            """{"type":"function","name":"clock"}""",
            """{"type":"function","name":"clock","description":"","parameters":{}}""",
            """{"type":"function","name":"clock","description":null,"strict":null,"parameters":null}""",
            """{"type":"function","name":"clock","strict":false,"parameters":{"type":"object","properties":{},"additionalProperties":false}}"""
        )
        for (raw in possibilities) {
            val flat = JSONObject(raw)
            val tool = ToolSpec.fromDeclaration(flat)
            assertTrue(flat.similar(ToolSpec.fromDeclaration(tool.toJson()).toResponsesJson()))
        }
        val builtin = ToolSpec("clock","clock",emptyList())
        assertFalse(builtin.toJson().getJSONObject("function").has("strict"))
        assertEquals(false,builtin.toResponsesJson().get("strict"))
        assertEquals(0,builtin.toResponsesJson().getJSONObject("parameters").getJSONObject("properties").length())
    }

    @Test fun rejectsResultsAndUnmappableFieldsInsteadOfInferringCapabilities() {
        for (raw in listOf(
            """{"type":"function_call","name":"lookup","arguments":"{}"}""",
            """{"type":"function_call_output","call_id":"lookup","output":"{}"}""",
            """{"role":"tool","content":"lookup"}""",
            """{"type":"function","function":{"name":"lookup"},"priority":"high"}""",
            """{"type":"function","name":"lookup","permissions":["shell"]}""",
            """{"type":"function","name":"lookup","strict":"true"}""",
            """{"type":"function","name":"lookup","parameters":[]}""",
            """{"type":"function","name":""}"""
        )) assertThrows(IllegalArgumentException::class.java) { ToolSpec.fromDeclaration(JSONObject(raw)) }
        val registry = ToolRegistry(emptyList())
        val declaration = ToolSpec.fromDeclaration(declaration())
        assertEquals(ToolExecution.Status.FAILED,registry.executeWithOutcome(declaration.name,"{}").status)
    }

    @Test fun pluginRegistryForwardsItsCompleteDeclarationWithoutAddingHostArguments() {
        val raw=declaration()
        val registered = object : ChatTool {
            override val spec = ToolSpec.fromDeclaration(raw)
            override fun execute(argumentsJson: String) = argumentsJson
        }
        val registry=ToolRegistry(listOf(registered))
        assertTrue(raw.similar(registry.specs().single().toResponsesJson()))
        assertEquals("""{"query":"Q7"}""",registry.execute("lookup","""{"query":"Q7"}"""))
    }
}
