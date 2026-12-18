package com.mindtravel.reduction.checks.desktopwindows.host.tools

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import java.io.File

internal fun verifyAssistantToolBinding(temp: File) {
    val plugins = ToolPlugins(File(temp, "assistant-binding").apply { mkdirs() })
    val packages = plugins.packages
    for (id in listOf("ext-z-binding", "ext-a-binding")) {
        packages.install(JSONObject().put("apiVersion",1).put("id",id).put("kind","tool").put("version",1)
            .put("name",id).put("description","fixture")
            .put("provider",JSONObject().put("tool",id.replace('-','_')).put("before","[").put("after","]")),false)
        packages.enable(id,true)
    }
    val local = plugins.assistantTools()
    val localNames = local.registry.specs().map { it.name }.toSet()
    check(localNames == setOf("ext_a_binding", "ext_z_binding") + plugins.nativeTools().map { it.spec.name })
    val scope = local.scope("realtime", "local")
    check(local.registry.execute("ext_a_binding", """{"text":"same input"}""") == "[same input]")
    packages.enable("ext-a-binding",false)
    packages.enable("ext-a-binding",true)
    check(local.registry.executeWithOutcome("ext_a_binding", """{"text":"stale"}""").status == ToolExecution.Status.FAILED)
    check(plugins.assistantTools().scope("realtime", "local") != scope)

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
    check(bound.registry.execute("local_fixture", """{"value":0.5}""") == """{"value":0.5}""" && called == 1)
    println("PASS shared Assistant binding preserves declarations, executor identity and stale-epoch rejection")
}
