package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.codex.CodexFixture
import com.mindtravel.reduction.plugin.model.codex.CodexModelSession
import com.mindtravel.reduction.plugin.model.codex.CodexRole
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CodexModelChoiceTest {
    @Test fun modelIsCheckedBeforeSendingAnything() {
        val trace=JSONArray()
        val chosen="gpt-6.3-astra"
        for ((event,actual) in listOf("CM01" to chosen,"CM02" to "other","CM03" to null)) {
            CodexFixture.create { config ->
                if (actual == null) config.put("thread_model_omit", true)
                else if (actual != chosen) config.put("thread_model_override", actual)
            }.use { fixture ->
                val result=runCatching {
                    CodexModelSession(fixture.executable, ModelCapabilities.unknown, chosen).use { session ->
                        session.probeThread(CancelSignal())
                    }
                }
                val threads=fixture.events("thread")
                assertEquals(event,1,threads.size)
                assertEquals(event,chosen,threads.single().optString("requestedModel"))
                assertTrue(event,fixture.events("turn").isEmpty())
                assertEquals(event,actual==chosen,result.isSuccess)
                trace.put(JSONArray().put(JSONObject().put("event",event).put("state",if(result.isSuccess)"Ready" else "Stopped")))
            }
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
            CodexModelSession(executable,ModelCapabilities.received(listOf("text","image"),"discovered"),model).use { session ->
                session.probeThread(CancelSignal())
            }
        }
        check(ids.distinct().size==2)
        println("PASS two independent ChatGPT threads confirmed $model before any turn")
    }
}
