package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.support.codex.CodexModelSession
import com.mindtravel.reduction.plugin.model.support.codex.CodexWire
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.ModelSelections
import com.mindtravel.reduction.runtime.model.LocalModelCatalog
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.StringWriter

class CodexRoleTest {
    private val input = ModelInput(listOf(ChatMessage(Role.USER,"测试")),listOf(ToolSpec("read","读取",emptyList())))
    private val config = JSONObject().put("features",JSONObject(CodexWire.disabled.associateWith { false }))
        .put("web_search","disabled").put("model_provider","openai").put("chatgpt_base_url","https://chatgpt.com/backend-api/")
        .put("notify",JSONArray()).put("mcp_servers",JSONObject()).put("plugins",JSONObject())

    @Test fun projectScopeAndNoApi() {
        val empty = RoleModelProfile("deepseek", emptyMap())
        val exe = File(System.getProperty("java.home"),"bin/java").absoluteFile
        val selection = CodexRole("my-project",exe.path,"my-project")
        assertTrue(empty.missingApi())
        assertTrue(selection.locked)
        assertFalse(CodexRole("other",exe.path,"my-project").locked)
        assertFalse(CodexRole("other",exe.path,"*").locked)
        assertTrue(LocalModelCatalog(selection).selected(null))
        assertTrue(LocalModelCatalog(CodexRole("other",null,null)).selected("codex-subscription"))
        assertFalse(LocalModelCatalog(CodexRole("other",null,null)).selected(null))
    }

    @Test fun oneEnvironmentParserDrivesModelAndLocalAgentProjects() {
        val env=mapOf("REDUCTION_LOCAL_AGENT_PROJECT" to "beta")
        assertEquals("beta",com.mindtravel.reduction.runtime.model.LocalAgentEnvironment.project(env))
        assertTrue(com.mindtravel.reduction.runtime.model.LocalAgentEnvironment.enabled("beta",env))
        assertFalse(com.mindtravel.reduction.runtime.model.LocalAgentEnvironment.enabled("other",env))
        assertNull(com.mindtravel.reduction.runtime.model.LocalAgentEnvironment.project(mapOf("REDUCTION_CODEX_PROJECT" to "beta")))
    }

    @Test fun roleCheckDoesNotRequireGlobalApi() {
        val empty = RoleModelProfile("deepseek", emptyMap())
        fun models(project:String, path:String?) = WorkspaceRoleModels(
            { RoleModels(empty,empty,empty) },ModelSelections(emptyList()),
            TestChatGateway { _,_ -> error("unexpected API fallback") },{error("no diagnostics needed")},{_,_,_->},
            localModels=LocalModelCatalog(CodexRole(project,path,"only-this")))
        assertEquals(CodexRole.UNAVAILABLE,models("only-this",null).configurationProblem(null))
        assertFalse(models("another",null).configured(null))
        val exe=System.getenv("REDUCTION_CODEX_EXE") ?: return
        assertTrue(models("only-this",exe).configured(null))
        assertFalse(models("another",exe).configured(null))
    }

    @Test fun optionalReadOnlyEnvironment() {
        val exe=System.getenv("REDUCTION_CODEX_EXE") ?: return
        CodexModelSession(File(exe),com.mindtravel.reduction.runtime.model.ModelCapabilities.unknown).use { session ->
            val flags=session.withServer(CancelSignal(),emptyList(),20) { it.isolationOverrides() }
            assertTrue(session.withServer(CancelSignal(),flags,20) { it.isolationOverrides() }.isEmpty())
        }
    }

    @Test fun protocol() {
        val traces = JSONArray()
        fun run(name:String="", text:String="好", auth:String="chatgpt",bad:Boolean=false,cancel:Boolean=false,switched:Boolean=false) {
            val trace = JSONArray()
            fun edge(event:String,state:String) { trace.put(JSONObject().put("event",event).put("state",state)) }
            val writer = StringWriter()
            val output = JSONObject().put("text",text).put("tool",name).put("arguments","{}")
            val content = JSONObject().put("type","agentMessage").put("text",output.toString())
            val configReply = JSONObject(config.toString()).apply { if(bad)getJSONObject("features").put("apps",true) }
            val responses = listOf(
                """{"id":1,"result":{}}""",
                """{"id":2,"result":{"account":{"type":"$auth"}}}""",
                """{"id":3,"result":{"config":$configReply}}""",
                """{"id":4,"result":{"modelProvider":"openai","sandbox":{"type":"readOnly","networkAccess":false},"thread":{"id":"demo"}}}""",
                """{"id":5,"result":{"account":{"type":"${if(switched)"apiKey" else "chatgpt"}"}}}""",
                """{"id":6,"result":{"turn":{"id":"abc"}}}""",
                """{"method":"item/completed","params":{"threadId":"demo","turnId":"abc","item":$content}}""",
                """{"method":"turn/completed","params":{"threadId":"demo","turn":{"id":"abc","status":"completed"}}}"""
            )
            val wire = CodexWire(responses.joinToString("\n").reader().buffered(), writer.buffered())
            val request = input.copy(cancellation=com.mindtravel.reduction.runtime.api.CancelSignal())
            if(cancel)request.cancellation.cancel()
            edge("CR01","Checking")
            val result = runCatching { wire.run(request,com.mindtravel.reduction.runtime.model.ModelCapabilities.received(listOf("text","image"),"discovered")) }
            val sent = writer.toString().trim().lines().filter(String::isNotBlank).map(::JSONObject)
            if(cancel || bad || auth!="chatgpt" || name=="other" || switched) {
                assertTrue(result.isFailure)
                if(name!="other")assertTrue(sent.none { it.optString("method")=="turn/start" })
                edge(if(cancel)"CR05" else "CR02","Stopped")
            } else {
                val params=sent.single{it.getString("method")=="thread/start"}.getJSONObject("params")
                assertTrue(params.getBoolean("ephemeral"))
                assertEquals(0,params.getJSONArray("environments").length())
                assertEquals("read-only",params.getString("sandbox"))
                assertTrue(sent.last().getJSONObject("params").has("outputSchema"))
                val observed = result.getOrThrow()
                if(name.isBlank()) {
                    assertEquals(ChatStreamEvent.Content(text),observed.first())
                    edge("CR03","Answer")
                } else {
                    assertEquals(name,(observed.first() as ChatStreamEvent.ToolCallDelta).name)
                    edge("CR04","Tool")
                }
                assertEquals(ChatStreamEvent.Done,observed.last())
            }
            traces.put(trace)
        }
        run();run("read","");run("other","");run(auth="apiKey");run(bad=true);run(cancel=true);run(switched=true)
        System.getenv("REDUCTION_CODEX_ROLE_TRACE")?.let { File(it).writeText(traces.toString()) }
    }
}
