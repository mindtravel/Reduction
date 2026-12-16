package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.workspace.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalAgentToolTest {
    @get:Rule val temp = TemporaryFolder()

    private class CodexPlugin(private val program: File, private val login: Boolean) : SubscriptionModelPlugin {
        override val provider = "codex-subscription"
        override val name = "Codex"
        override val defaultModel = "gpt-6.3-astra"
        override val installed = true
        override val locked = false
        override val unavailable = ""
        override val agent = "codex"
        override val agentLabel = "Codex CLI"
        override val executable = program
        override val keepsSessionAcrossTurns = true
        override fun discover(signal: CancelSignal): DiscoveredModels = error("not used")
        override fun validate(model: String, effort: String?) = Unit
        override fun open(model: String, capabilities: ModelCapabilities): ModelSession = error("not used")
        override fun localAgentArguments(task: String) = listOf("exec", "--sandbox", "workspace-write", "--", task)
        override fun localAgentReady(executable: File) = login
    }

    @Test fun offeredAndCheckedInTheSameDraft() {
        val draft = temp.newFolder("draft").canonicalFile
        val evidence = JSONArray()
        fun exercise(agentName: String, project: String = "demo", grant: TicketGrant = TicketGrant(groups=setOf("workspace.mutate")),
                     assigned: Boolean = true, revoke: Boolean = false, login: Boolean = true,
                     exit: Int = 0, inject: Boolean = false) {
            val name = agentName.lowercase()
            val program = File(temp.root,name+".exe").canonicalFile
            if(agentName == "CODEX") {
                program.writeText("echo review-me\nexit ${exit}\n")
            } else program.writeText("fixture")
            program.setExecutable(true)
            val commands = mutableListOf<List<String>>()
            val sandbox = object : WorkspaceSandbox {
                override fun commandDirectory(hostDirectory: File) = hostDirectory.path
                override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
                override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                                 channel: SandboxCardChannel?, stillAuthorized: () -> Unit): SandboxResult {
                    stillAuthorized()
                    assertEquals(draft,policy.cwd)
                    assertEquals(listOf(draft),policy.writableRoots)
                    assertNull(channel)
                    assertTrue(policy.environment.isEmpty())
                    assertEquals(program.path,argv.first())
                    commands.add(argv)
                    policy.onSupervisorStarted?.invoke(111L)
                    val probe = agentName != "CODEX" && commands.size == 1
                    val text = when {
                        !probe -> if (agentName == "CODEX") "review-me\n" else "review-me"
                        agentName == "CLAUDE" -> """{"loggedIn":$login,"extra":"private"}"""
                        else -> ""
                    }
                    val probeExit = if(agentName == "DSH" && !login) 2 else 0
                    return SandboxResult(if(probe) probeExit else exit,text,"",false,false,false,true,111L,emptyList(),false)
                }
            }
            var active = assigned
            val catalog = WorkspaceTools({grant.workspace},{},{grant})
            val access = WorkspaceCommandAccess(listOf(WorkspaceCommandMount(draft,true)),emptyList()) {}
            val env = mapOf("REDUCTION_LOCAL_AGENT_PROJECT" to "demo","REDUCTION_${agentName}_EXE" to program.path)
            val plugins = if (agentName == "CODEX") listOf<SubscriptionModelPlugin>(CodexPlugin(program, login)) else emptyList()
            val tool = LocalAgentTool.forTicket("demo",draft,sandbox,access,CancelSignal(),{active},{grant},env=env +
                ("REDUCTION_LOCAL_AGENT_PROJECT" to project), subscriptionPlugins = plugins)
            if(tool!=null) catalog.register(tool,"workspace")
            val listed = "local_agent" in catalog.enabled(listOf("local_agent"))
            assertEquals(assigned && project=="demo" && grant.permitsGroup("workspace.mutate") &&
                grant.workspace.permitsTool("shell") && grant.workspace.permitsTool("local_agent"), listed)
            if(revoke) active=false
            val args=JSONObject().put("agent",name).put("task","make one change")
            if(inject) args.remove("task")
            val answer = try { catalog.invokeWithOutcome("local_agent",args) } catch (_: ToolProblem) { null }
            val review = answer?.status==ToolExecution.Status.SUCCEEDED
            assertEquals(listed && !revoke && !inject && login && exit==0,review)
            assertEquals(when {
                !listed || revoke || inject -> 0
                !login -> if(agentName == "CODEX") 0 else 1
                else -> if(agentName == "CODEX") 1 else 2
            },commands.size)
            if(agentName != "CODEX" && commands.isNotEmpty()) assertFalse(commands.first().contains("make one change"))
            if(commands.isNotEmpty() && (agentName=="CODEX" || commands.size==2)) assertEquals("make one change",commands.last().last())
            if(review) assertTrue(answer!!.text.contains("review-me"))
            else assertFalse(answer?.text.orEmpty().contains("review-me"))
            assertFalse(answer?.text.orEmpty().contains("private"))
            val reason=when {
                revoke || inject -> "run"
                !login -> "account"
                else -> ""
            }
            evidence.put(JSONObject().put("listed",listed).put("calls",commands.size).put("review",review)
                .put("checked",listed&&!revoke&&!inject&&login).put("reason",reason))
        }
        for(agent in LocalAgent.entries) {
            exercise(agent.name)
            exercise(agent.name,login=false)
            exercise(agent.name,exit=7)
        }
        exercise("CODEX")
        exercise("CODEX",login=false)
        exercise("CODEX",exit=7)
        exercise("CODEX",project="*")
        exercise("CODEX",assigned=false)
        exercise("CODEX",revoke=true)
        exercise("CODEX",inject=true)
        exercise("CODEX",grant=TicketGrant.legacy(WorkspaceGrant()))
        exercise("CODEX",grant=TicketGrant(WorkspaceGrant(denyTools=setOf("shell")),groups=setOf("workspace.mutate")))
        File("build/local-agent-tool.json").writeText(evidence.toString())
    }
}
