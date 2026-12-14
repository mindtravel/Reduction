package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.util.UUID

/** Stdio protocol. The only output is a candidate model response for the existing harness. */
internal class CodexWire(private val input: BufferedReader, private val output: BufferedWriter) {
    companion object {
        val disabled = setOf("shell_tool","unified_exec","view_image","image_generation","apps","hooks","multi_agent",
            "multi_agent_v2","js_repl","memories","remote_control","browser_use","computer_use")
        val flags = disabled.map { "features.$it=false" } + listOf("model_provider=\"openai\"","web_search=\"disabled\"","notify=[]")
        private val schema = JSONObject("""{"type":"object","additionalProperties":false,
            "properties":{"text":{"type":"string"},"tool":{"type":"string"},"arguments":{"type":"string"}},
            "required":["text","tool","arguments"]}""")
    }

    private fun read(): JSONObject = JSONObject(input.readLine() ?: error("EOF")).also {
        require(!(it.has("method") && it.has("id")) && !it.has("error"))
        require(it.optString("method") !in setOf("account/updated","model/rerouted","error"))
    }

    private fun call(id:Int, name:String, params:JSONObject): JSONObject {
        output.write(JSONObject().put("method",name).put("id",id).put("params",params).toString())
        output.newLine()
        output.flush()
        repeat(64) {
            val message=read()
            if(message.has("id")) {
                require(message.get("id")==id)
                return message.getJSONObject("result")
            }
            require(message.getString("method") !in setOf("turn/completed","item/completed"))
        }
        error("Missing response")
    }

    /** Configuration is inspected before any thread or user input reaches the CLI. */
    fun isolationOverrides(): List<String> {
        check(CodexSubscription.exchange(input,output,experimental=true)==CodexSubscription.Status.Ready)
        val config=call(3,"config/read",JSONObject().put("includeLayers",false)).getJSONObject("config")
        check(config.getString("model_provider")=="openai" && config.isNull("openai_base_url"))
        check(config.getString("chatgpt_base_url").trimEnd('/')=="https://chatgpt.com/backend-api")
        check(config.getString("web_search")=="disabled" && config.getJSONArray("notify").length()==0)
        check(disabled.all { config.getJSONObject("features").get(it)==false })
        return listOf("mcp_servers","plugins").flatMap { group ->
            val entries=config.getJSONObject(group)
            entries.keySet().filter { entries.getJSONObject(it).opt("enabled")!=false }.map { name ->
                require(name.matches(Regex("[a-zA-Z0-9_@-]{1,120}")))
                "$group.$name.enabled=false"
            }
        }
    }

    private fun restrictions() = JSONObject().put("environments",JSONArray()).put("approvalPolicy","never")

    fun prepareThread(model: String = "default"): String {
        check(isolationOverrides().isEmpty())
        val thread=call(4,"thread/start",restrictions()
            .putOpt("model",model.takeUnless { it=="default" })
            .put("modelProvider","openai").put("allowProviderModelFallback",false)
            .put("sandbox","read-only").put("ephemeral",true)
            .put("baseInstructions","Respond to the supplied conversation according to its system messages. Return JSON only. For a final reply set text, leave tool empty and set arguments to {} as a string. For one host tool request set tool to its declared name, arguments to a JSON object encoded as a string, and text to empty. Do not execute anything."))
        check(thread.getString("modelProvider")=="openai")
        check(model=="default" || thread.optString("model")==model) { "Codex 未使用指定模型" }
        val sandbox=thread.getJSONObject("sandbox")
        check(sandbox.getString("type")=="readOnly" && (!sandbox.has("networkAccess") || sandbox.get("networkAccess")==false))
        val identity=thread.getJSONObject("thread")
        check(identity.opt("ephemeral") != false)
        // Recheck after thread startup and before disclosing any conversation content.
        val account=call(5,"account/read",JSONObject().put("refreshToken",false))
        check(account.getJSONObject("account").getString("type")=="chatgpt")
        return identity.getString("id").also { check(it.isNotBlank()) }
    }

    fun run(request: ModelInput, model: String = "default"): List<ChatStreamEvent> {
        request.cancellation.ensureActive()
        val threadId=prepareThread(model)
        val context=JSONObject().put("messages",JSONArray(request.messages.map { it.toJson() }))
            .put("tools",JSONArray(request.tools.map { it.toJson() })).put("toolRequirement",request.requirement.name)
        request.cancellation.ensureActive()
        val turn=call(6,"turn/start",restrictions().put("threadId",threadId).put("outputSchema",schema)
            .put("input",JSONArray().put(JSONObject().put("type","text").put("text",context.toString()))))
        val turnId=turn.getJSONObject("turn").getString("id")
        var reply:String?=null
        while(true) {
            request.cancellation.ensureActive()
            val event=read()
            val method=event.getString("method")
            if(method !in setOf("item/started","item/completed","turn/completed"))continue
            val params=event.getJSONObject("params")
            check(params.getString("threadId")==threadId)
            if(method=="turn/completed") {
                val result=params.getJSONObject("turn")
                check(result.getString("id")==turnId && result.getString("status")=="completed" && result.isNull("error"))
                return decode(request,JSONObject(requireNotNull(reply)))
            }
            check(params.getString("turnId")==turnId)
            val item=params.getJSONObject("item")
            when(item.getString("type")) {
                "agentMessage" -> if(method=="item/completed" && item.optString("phase")!="commentary") {
                    check(reply==null)
                    reply=item.getString("text")
                }
                "userMessage","reasoning" -> Unit
                else -> error("Unexpected native tool")
            }
        }
    }

    private fun decode(request:ModelInput, answer:JSONObject):List<ChatStreamEvent> {
        val text=answer.getString("text")
        val tool=answer.getString("tool")
        val args=JSONObject(answer.getString("arguments"))
        val event=if(tool.isEmpty()) {
            check(request.requirement!=ToolRequirement.REQUIRED && text.isNotBlank() && args.isEmpty)
            ChatStreamEvent.Content(text)
        } else {
            check(request.requirement!=ToolRequirement.NONE && text.isEmpty() && request.tools.any { it.name==tool })
            ChatStreamEvent.ToolCallDelta(0,UUID.randomUUID().toString(),tool,args.toString())
        }
        return listOf(event,ChatStreamEvent.Finished(if(tool.isEmpty())"stop" else "tool_calls"),ChatStreamEvent.Done)
    }
}
