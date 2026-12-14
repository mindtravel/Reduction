package com.mindtravel.reduction.plugin.model.support.codex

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
        CodexModelSession(File("unused"),discovered,"sample").use { session ->
            assertEquals(ToolEnforcement.AUTO,session.negotiate(request).enforcement)
            val failure = assertThrows(ModelFailure::class.java) {
                session.negotiate(request.copy(requiredOutput=ModelContent.IMAGE))
            }
            assertEquals(ModelFailureKind.UNSUPPORTED,failure.kind)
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
        fun run(outcome:String,input:ModelInput=request) {
            val writer=StringWriter()
            val config=JSONObject().put("features",JSONObject(CodexWire.disabled.associateWith { false }))
                .put("web_search","disabled").put("model_provider","openai").put("chatgpt_base_url","https://chatgpt.com/backend-api/")
                .put("notify",JSONArray()).put("mcp_servers",JSONObject()).put("plugins",JSONObject())
            val result=JSONObject().put("text",if(outcome=="IO07") "" else "看到了")
                .put("tool",if(outcome=="IO07") "inspect" else "").put("arguments","{}")
            if(outcome=="IO08" && input.requirement!=ToolRequirement.REQUIRED)result.put("unknownOutput","not text")
            val auth=if(outcome=="IO02") "apiKey" else "chatgpt"
            val actual=if(outcome=="IO05") "changed" else "sample"
            val media=if(outcome=="IO04") """["text"]""" else """["text","image","audio"]"""
            val item=JSONObject().put("type","agentMessage").put("text",result.toString())
            val replies=listOf(
                """{"id":1,"result":{}}""",
                """{"id":2,"result":{"account":{"type":"$auth"}}}""",
                """{"id":3,"result":{"config":$config}}""",
                """{"id":4,"result":{"modelProvider":"openai","model":"$actual","sandbox":{"type":"readOnly"},"thread":{"id":"T"}}}""",
                """{"id":5,"result":{"account":{"type":"chatgpt"}}}""",
                """{"id":6,"result":{"turn":{"id":"turn"}}}""",
                """{"method":"item/completed","params":{"threadId":"T","turnId":"turn","item":$item}}""",
                """{"method":"turn/completed","params":{"threadId":"T","turn":{"id":"turn","status":"completed"}}}"""
            )
            val wire=CodexWire(replies.joinToString("\n").reader().buffered(),writer.buffered())
            val capabilities=if(outcome=="IO04") ModelCapabilities.received(listOf("text"),"discovered")
                else ModelCapabilities.received(listOf("text","image"),"discovered")
            val response=runCatching { wire.run(input,capabilities,"sample") }
            val raw=writer.toString()
            val calls=raw.lines().filter(String::isNotBlank).map(::JSONObject)
            if(outcome in setOf("IO02","IO04","IO05")){
                assertTrue(outcome,response.isFailure)
                assertFalse(outcome,calls.any { it.getString("method")=="turn/start" })
                assertFalse(raw.contains(first.base64)||raw.contains("图上是什么"))
                if(outcome=="IO02")trace(edge(outcome,"Blocked")) else trace(bound,edge(outcome,"Blocked"))
                return
            }
            val params=calls.single{it.getString("method")=="turn/start"}.getJSONObject("params")
            val schema=params.getJSONObject("outputSchema").getJSONObject("properties")
            if (input.requirement==ToolRequirement.REQUIRED) {
                assertEquals(listOf("inspect"),schema.getJSONObject("tool").getJSONArray("enum").toList())
                assertEquals(listOf(""),schema.getJSONObject("text").getJSONArray("enum").toList())
                if(outcome=="IO08") assertEquals(ModelFailureKind.MISSING_REQUIRED_TOOL,(response.exceptionOrNull() as ModelFailure).kind)
            } else assertFalse(schema.getJSONObject("text").has("enum"))
            val parts=params.getJSONArray("input")
            assertEquals(3,parts.length())
            val text=parts.getJSONObject(0).getString("text")
            assertFalse(text.contains(first.base64)||text.contains(second.base64))
            val messages=JSONObject(text).getJSONArray("messages")
            assertEquals("call1",messages.getJSONObject(1).getString("tool_call_id"))
            assertEquals(listOf(1,2,2),(0..2).map { messages.getJSONObject(it).getJSONArray("images").getJSONObject(0).getInt("imageNumber") })
            listOf(first,second).forEachIndexed { index,image->
                val part=parts.getJSONObject(index+1)
                assertEquals("image",part.getString("type"))
                assertEquals("data:"+image.mediaType+";base64,"+image.base64,part.getString("url"))
            }
            if(outcome=="IO08"){
                assertTrue(response.isFailure)
                trace(bound,sent,edge(outcome,"Failed"))
                return
            }
            val events=response.getOrThrow()
            if(outcome=="IO07")assertEquals("inspect",(events.first() as ChatStreamEvent.ToolCallDelta).name)
            else assertEquals(ChatStreamEvent.Content("看到了"),events.first())
            assertEquals(ChatStreamEvent.Done,events.last())
            trace(bound,sent,edge(outcome,"Done"))
        }
        for(event in listOf("IO02","IO04","IO05","IO06","IO07","IO08"))run(event)
        val required=request.copy(requirement=ToolRequirement.REQUIRED)
        run("IO07",required)
        run("IO08",required)
        run("IO06") // A previous turn's schema must never narrow the next role.
        run("IO04",request.copy(requiredOutput=ModelContent.IMAGE))
        run("IO04",request.copy(messages=listOf(ChatMessage(Role.USER,"test",images=listOf(first.copy(mediaType="text/plain"))))))
        val host=ModelCapabilities.received(listOf("text","audio","image"),"discovered")
        assertEquals(setOf(ModelContent.TEXT,ModelContent.IMAGE),host.inputs)
        assertEquals(setOf(ModelContent.TEXT),host.outputs)
        // A real blocked child must be gone before the client may report cancellation.
        val child=ProcessBuilder(File(System.getProperty("java.home"),"bin/java").absolutePath,
            "-cp",listOf(Wait::class.java,Unit::class.java).joinToString(File.pathSeparator) {
                File(it.protectionDomain.codeSource.location.toURI()).absolutePath
            },Wait::class.java.name).start()
        try {
            val cancel=com.mindtravel.reduction.runtime.api.CancelSignal()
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
