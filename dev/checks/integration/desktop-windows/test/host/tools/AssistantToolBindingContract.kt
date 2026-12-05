package com.mindtravel.reduction.checks.desktopwindows.host.tools

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal fun verifyAssistantToolBinding(temp: File) {
    val plugins = ToolPlugins(File(temp, "assistant-binding").apply { mkdirs() })
    val packages = plugins.packages
    for (id in listOf("ext-z-binding", "ext-a-binding")) {
        packages.install(JSONObject().put("apiVersion",1).put("id",id).put("kind","tool").put("version",1)
            .put("name",id).put("description","fixture")
            .put("provider",JSONObject().put("tool",id.replace('-','_')).put("before","[").put("after","]")),false)
        packages.enable(id,true)
    }
    val local = plugins.assistantTools(AssistantToolExposure.LOCAL)
    val phone = plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE)
    fun declarations(registry: ToolRegistry) = JSONArray(registry.specs().map { it.toResponsesJson() })
    val entries = packages.installed().filter { it.enabled && it.kind == "tool" }.sortedBy { it.id }
    // These are the former assembly formulas, retained only as compatibility-of-behavior assertions.
    check(declarations(local.registry).similar(declarations(ToolRegistry(packages.tools() + plugins.nativeTools()))))
    check(declarations(phone.registry).similar(declarations(ToolRegistry(packages.tools(entries)))))
    val expectedScope = JSONArray(listOf("phone/fixture", "turn", JSONArray(entries.map { JSONArray(listOf(it.id,it.epoch)) }))).toString()
    val scope = MessageDigest.getInstance("SHA-256").digest(expectedScope.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    check(phone.scope("phone/fixture", "turn") == scope)
    check(phone.scope("phone/other", "turn") != scope && phone.scope("phone/fixture", "other") != scope)
    check(phone.registry.execute("ext_a_binding", """{"text":"same input"}""") == "[same input]")
    packages.enable("ext-a-binding",false)
    packages.enable("ext-a-binding",true)
    check(phone.registry.executeWithOutcome("ext_a_binding", """{"text":"stale"}""").status == ToolExecution.Status.FAILED)
    check(plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE).scope("phone/fixture", "turn") != scope)

    val raw = JSONObject("""{"type":"function","name":"local_fixture","strict":true,"parameters":{
      "type":"object","properties":{"value":{"anyOf":[{"type":"number","minimum":0.25},{"type":"null"}]}},
      "required":["value"],"additionalProperties":false}}""")
    var called = 0
    val native = object : ChatTool {
        override val spec = ToolSpec.fromDeclaration(raw)
        override fun execute(argumentsJson: String): String { called++; return argumentsJson }
    }
    val bound = AssistantToolBinding(listOf(native), emptyList())
    check(bound.tools.single() === native && "local_fixture" in bound.registry)
    check(bound.registry.specs().single().toResponsesJson().similar(raw))
    check(bound.permitsInferenceTool("local_fixture"))
    check(bound.registry.execute("local_fixture", """{"value":0.5}""") == """{"value":0.5}""" && called == 1)
    check(!phone.permitsInferenceTool("local_fixture"))
    check(phone.registry.executeWithOutcome("local_fixture", "{}").status == ToolExecution.Status.FAILED && called == 1)
    val facadeNames = listOf(WorkspaceAssistantProtocol.SEND_REQUEST, WorkspaceAssistantProtocol.READ_RESULT)
    check(facadeNames.all(phone::permitsInferenceTool))
    check(facadeNames.none { it in phone.registry }) // Client-owned façade, not a fabricated host executor.
    println("PASS shared Assistant binding preserves declarations, executor identity, client façade, exposure and stale-epoch rejection")
}
