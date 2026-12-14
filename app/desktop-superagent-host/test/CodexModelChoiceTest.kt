package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.support.codex.CodexModelSession
import com.mindtravel.reduction.plugin.model.support.codex.CodexWire
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.StringWriter

class CodexModelChoiceTest {
    @Test fun modelIsCheckedBeforeSendingAnything() {
        val trace=JSONArray()
        val config = JSONObject().put("features",JSONObject(CodexWire.disabled.associateWith { false }))
            .put("web_search","disabled").put("model_provider","openai").put("chatgpt_base_url","https://chatgpt.com/backend-api/")
            .put("notify",JSONArray()).put("mcp_servers",JSONObject()).put("plugins",JSONObject())
        val chosen="gpt-6.3-astra"
        for ((event,actual) in listOf("CM01" to chosen,"CM02" to "other","CM03" to null)) {
            val writer=StringWriter()
            val account=JSONObject("""{"account":{"type":"chatgpt"}}""")
            val thread=JSONObject("""{"modelProvider":"openai","sandbox":{"type":"readOnly"},"thread":{"id":"example"}}""")
                .putOpt("model",actual)
            val input=listOf(JSONObject(),account,JSONObject().put("config",config),thread,account)
                .mapIndexed { i, result -> JSONObject().put("id",i+1).put("result",result) }.joinToString("\n")
            val wire=CodexWire(input.reader().buffered(),writer.buffered())
            val result=runCatching { wire.prepareThread(chosen) }
            val calls=writer.toString().trim().lines().map(::JSONObject)
            assertEquals(event,chosen,calls.single { it.getString("method")=="thread/start" }.getJSONObject("params").getString("model"))
            assertFalse(calls.any { it.getString("method")=="turn/start" })
            assertEquals(event,actual==chosen,result.isSuccess)
            trace.put(JSONArray().put(JSONObject().put("event",event).put("state",if(result.isSuccess)"Ready" else "Stopped")))
        }
        File("build/codex-choice.json").writeText(trace.toString())
    }
}

/** Real subscription preflight only. No turn/start and no user messages. */
object CodexModelPreflight {
    @JvmStatic fun main(args:Array<String>) {
        val executable=File(requireNotNull(System.getenv("REDUCTION_CODEX_EXE")))
        val model=args.single()
        val metadata = CodexRole("preview",executable.path,"preview").discover(CancelSignal())
        check(metadata.login=="ready")
        val selected = requireNotNull(metadata.models[model])
        check(com.mindtravel.reduction.runtime.api.model.ModelContent.IMAGE in selected.inputs)
        println("PASS ChatGPT discovery $model "+selected.toJson())
        val ids=List(2) {
            CodexModelSession(executable,com.mindtravel.reduction.runtime.model.ModelCapabilities.received(listOf("text","image"),"discovered"),model).use { session ->
                val flags=session.withServer(CancelSignal(),emptyList(),20) { it.isolationOverrides() }
                session.withServer(CancelSignal(),flags,20) { it.prepareThread(model) }
            }
        }
        check(ids.distinct().size==2)
        println("PASS two independent ChatGPT threads confirmed $model before any turn")
    }
}
