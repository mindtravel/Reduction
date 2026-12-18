package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.codex.CodexFixture
import com.mindtravel.reduction.plugin.model.codex.CodexModelSession
import com.mindtravel.reduction.plugin.model.codex.CodexRole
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

class CodexRoleTest {
    private val input = ModelInput(listOf(ChatMessage(Role.USER,"测试")),listOf(ToolSpec("read","读取",emptyList())))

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
            assertTrue(session.probeThread(CancelSignal()).isNotBlank())
        }
    }

    @Test fun protocol() {
        val traces = JSONArray()
        fun run(name:String="", text:String="好", auth:String="chatgpt",bad:Boolean=false,cancel:Boolean=false,switched:Boolean=false) {
            val trace = JSONArray()
            fun edge(event:String,state:String) { trace.put(JSONObject().put("event",event).put("state",state)) }
            val scenario=JSONObject().apply {
                val tool = if(name.isBlank()) JSONArray() else JSONArray().put(name)
                put("turns",JSONArray().put(tool))
                put("final",text)
            }
            CodexFixture.create(scenario) { config ->
                if(bad)config.remove("project_doc_max_bytes")
                if(auth!="chatgpt")config.put("login_fail",true)
                if(switched)config.put("account_switch_after_thread",true)
            }.use { fixture ->
                val request = input.copy(cancellation=com.mindtravel.reduction.runtime.api.CancelSignal())
                if(cancel)request.cancellation.cancel()
                edge("CR01","Checking")
                val result = runCatching {
                    CodexModelSession(fixture.executable,com.mindtravel.reduction.runtime.model.ModelCapabilities.received(listOf("text","image"),"discovered")).use { session ->
                        session.negotiate(request)
                        val events=mutableListOf<ChatStreamEvent>()
                        session.stream(request){events+=it}
                        events
                    }
                }
                val turns=fixture.events("turn")
                if(cancel || bad || auth!="chatgpt" || name=="other" || switched) {
                    assertTrue(name,result.isFailure)
                    if(name!="other")assertTrue(name,turns.isEmpty())
                    edge(if(cancel)"CR05" else "CR02","Stopped")
                } else {
                    val observed = result.getOrThrow()
                    val thread=fixture.events("thread").single()
                    assertTrue(thread.optBoolean("ephemeral"))
                    assertEquals(0,thread.getJSONArray("environments").length())
                    assertEquals("read-only",thread.getString("sandbox"))
                    assertEquals("Respond to the supplied messages.",thread.getString("baseInstructions"))
                    assertEquals("",thread.getString("developerInstructions"))
                    assertEquals(listOf("read"),thread.getJSONArray("tools").toList())
                    if(name.isBlank()) {
                        assertEquals(ChatStreamEvent.Content(text),observed.first())
                        edge("CR03","Answer")
                    } else {
                        assertEquals(name,(observed.first() as ChatStreamEvent.ToolCallDelta).name)
                        edge("CR04","Tool")
                    }
                    assertEquals(ChatStreamEvent.Done,observed.last())
                }
            }
            traces.put(trace)
        }
        run();run("read","");run("other","");run(auth="apiKey");run(bad=true);run(cancel=true);run(switched=true)
        System.getenv("REDUCTION_CODEX_ROLE_TRACE")?.let { File(it).writeText(traces.toString()) }
    }
}
