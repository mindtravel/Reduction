package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.concurrent.TimeUnit

class CodexModalitiesTest {
    private val first = ChatImage("截图","image/png","AQIDBA==")
    private val second = ChatImage("回执","image/jpeg","BQYHCA==")
    private val request = ModelInput(listOf(
        ChatMessage(Role.USER,"图上是什么？",images=listOf(first)),
        ChatMessage(Role.TOOL,"收到回执",toolCallId="call1",images=listOf(second)),
        ChatMessage(Role.USER,"工具补图",images=listOf(second))
    ),listOf(ToolSpec("inspect","检查",emptyList())))

    @Test fun subscriptionAcceptsPicturesBeforeOpeningTheTransport() {
        val discovered=ModelCapabilities.received(listOf("text","image"),"discovered")
        CodexFixture.create(mutateConfig = { config ->
            // An unobservable config is never reached: negotiation fails before the process starts.
        }).use { fixture ->
            CodexModelSession(fixture.executable,discovered,"sample").use { session ->
                assertEquals(ToolEnforcement.AUTO,session.negotiate(request).enforcement)
                val failure = assertThrows(ModelFailure::class.java) {
                    session.negotiate(request.copy(requiredOutput=ModelContent.IMAGE))
                }
                assertEquals(ModelFailureKind.UNSUPPORTED,failure.kind)
            }
            assertTrue(fixture.events("start").isEmpty())
        }
        CodexModelSession(File("unused"),ModelCapabilities.unknown,"sample").use { session ->
            val failure = assertThrows(ModelFailure::class.java) { session.negotiate(request) }
            assertEquals(ModelFailureKind.UNSUPPORTED,failure.kind)
        }
    }

    @Test fun nativeInputAndCompletion() {
        val traces = JSONArray()
        fun edge(id: String,state: String) = JSONObject().put("event",id).put("state",state)
        val bound=edge("IO01","Bound")
        val sent=edge("IO03","Sent")
        fun trace(vararg events:JSONObject){traces.put(JSONArray(events.toList()))}
        val capabilities=ModelCapabilities.received(listOf("text","image"),"discovered")
        fun run(outcome:String,input:ModelInput=request,runCapabilities:ModelCapabilities=capabilities) {
            val scenario = JSONObject().apply {
                when (outcome) {
                    "IO07" -> put("turns", JSONArray().put(JSONArray().put("inspect")))
                    else -> put("turns", JSONArray().put(JSONArray()))
                }
                if (outcome == "IO08") put("final","没有调用工具")
                else if (outcome in setOf("IO03","IO06")) put("final","看到了")
            }
            CodexFixture.create(scenario) { config ->
                if (outcome == "IO02") config.put("login_fail", true)
                if (outcome == "IO05") config.put("thread_model_override", "changed")
            }.use { fixture ->
                val events = mutableListOf<ChatStreamEvent>()
                val result = runCatching {
                    CodexModelSession(fixture.executable, runCapabilities, "sample", progressTimeoutMillis = 500).use { session ->
                        session.negotiate(input)
                        session.stream(input) { events += it }
                    }
                }
                val starts=fixture.events("start")
                val turns=fixture.events("turn")
                when(outcome) {
                    "IO02" -> {
                        assertTrue(result.isFailure)
                        assertTrue(turns.isEmpty())
                        trace(edge("IO02","Blocked"))
                    }
                    "IO04" -> {
                        assertTrue(result.isFailure)
                        assertTrue(turns.isEmpty())
                        trace(bound,edge("IO04","Blocked"))
                    }
                    "IO05" -> {
                        assertTrue(result.isFailure)
                        assertTrue(turns.isEmpty())
                        assertFalse(fixture.trace().toString().contains("图上是什么"))
                        trace(bound,edge("IO05","Blocked"))
                    }
                    "IO08" -> {
                        assertTrue(result.isFailure)
                        assertEquals(ModelFailureKind.MISSING_REQUIRED_TOOL,(result.exceptionOrNull() as ModelFailure).kind)
                        trace(bound,sent,edge("IO08","Failed"))
                    }
                    else -> {
                        assertTrue(outcome + ": " + result.exceptionOrNull(), result.isSuccess)
                        if (outcome == "IO07") {
                            val call=events.first() as ChatStreamEvent.ToolCallDelta
                            assertEquals("inspect",call.name)
                        } else {
                            assertEquals(ChatStreamEvent.Content("看到了"),events.first())
                        }
                        assertEquals(ChatStreamEvent.Done,events.last())
                        if (outcome == "IO03") {
                            val raw=fixture.trace()
                            val injected=raw.single{it.optString("method")=="thread/inject_items"}
                            val items=injected.getJSONArray("items")
                            assertEquals(2,items.length())
                            val text=items.toString()
                            assertTrue(text.contains("图上是什么") || text.contains("收到回执"))
                            val turn=raw.single{it.optString("method")=="turn/start"}
                            val input=turn.getJSONArray("input")
                            assertTrue(input.toString().contains("工具补图"))
                            assertTrue(input.toString().contains("data:image/jpeg;base64,BQYHCA=="))
                            assertFalse(input.getJSONObject(0).getString("text").contains("base64"))
                            assertEquals(1,starts.size)
                            val serialized=raw.toString()
                            assertEquals("same image is sent once across injection and new input",1,Regex("BQYHCA==").findAll(serialized).count())
                        }
                        trace(bound,sent,if (outcome == "IO07") edge("IO07","Done") else edge("IO06","Done"))
                    }
                }
            }
        }
        run("IO02")
        run("IO04", runCapabilities=ModelCapabilities.received(listOf("text"),"discovered"))
        for(event in listOf("IO03","IO05","IO06","IO07"))run(event)
        run("IO07",request.copy(requirement=ToolRequirement.REQUIRED))
        run("IO08",request.copy(requirement=ToolRequirement.REQUIRED))
        run("IO04",request.copy(requiredOutput=ModelContent.IMAGE))
        run("IO04",request.copy(messages=listOf(ChatMessage(Role.USER,"test",images=listOf(first.copy(mediaType="text/plain"))))))
        val host=ModelCapabilities.received(listOf("text","audio","image"),"discovered")
        assertEquals(setOf(ModelContent.TEXT,ModelContent.IMAGE),host.inputs)
        assertEquals(setOf(ModelContent.TEXT),host.outputs)
        val child=ProcessBuilder(File(System.getProperty("java.home"),"bin/java").absolutePath,
            "-cp",listOf(Wait::class.java,Unit::class.java).joinToString(File.pathSeparator) {
                File(it.protectionDomain.codeSource.location.toURI()).absolutePath
            },Wait::class.java.name).start()
        try {
            val cancel=CancelSignal()
            cancel.onCancel { child.destroyForcibly() }
            child.outputStream.bufferedWriter().apply { write("request\n");flush() }
            assertEquals("accepted",child.inputStream.bufferedReader().readLine())
            cancel.cancel()
            confirmExit(child)
            assertFalse(child.isAlive)
            trace(bound,sent,edge("IO09","Cancelled"))
        } finally { if(child.isAlive)child.destroyForcibly() }
        val stuck=object: Process(){
            override fun waitFor(timeout:Long,unit:TimeUnit)=false
            override fun waitFor():Int=error("unexpected wait")
            override fun destroy()=Unit
            override fun exitValue():Int=throw IllegalThreadStateException()
            override fun getInputStream():InputStream=error("unused")
            override fun getErrorStream():InputStream=error("unused")
            override fun getOutputStream():OutputStream=error("unused")
        }
        assertEquals(ModelFailureKind.CLEANUP_FAILED,assertThrows(ModelFailure::class.java) { confirmExit(stuck) }.kind)
        trace(bound,sent,edge("IO10","Failed"))
        File("build/codex-modalities.json").writeText(traces.toString())
    }

    object Wait {
        @JvmStatic fun main(args:Array<String>){
            if (System.`in`.bufferedReader().readLine()=="request")println("accepted")
            Thread.sleep(30_000)
        }
    }
}
