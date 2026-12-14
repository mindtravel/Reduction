package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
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

    @Test fun offeredAndCheckedInTheSameDraft() {
        val draft = temp.newFolder("draft").canonicalFile
        val evidence = JSONArray()
        fun exercise(agent: LocalAgent, project: String = "demo", grant: TicketGrant = TicketGrant(groups=setOf("workspace.mutate")),
                     assigned: Boolean = true, revoke: Boolean = false, login: Boolean = true,
                     offline: Boolean = false, exit: Int = 0, inject: Boolean = false) {
            val program = File(temp.root,agent.name.lowercase()+".exe").canonicalFile
            File(temp.root,"codex-login.txt").writeText(if(login) "ok" else "api")
            if(agent == LocalAgent.CODEX) {
                program.writeText("""#!/bin/sh
if [ "$1" = "app-server" ]; then
  IFS= read -r line || exit 1
  printf '{"id":1,"result":{"userAgent":"fixture-1"}}\n'
  IFS= read -r line || exit 1
  IFS= read -r line || exit 1
  if [ "$(cat "$(dirname "$0")/codex-login.txt")" = "ok" ]; then
    printf '{"id":2,"result":{"account":{"type":"chatgpt","email":"fixture@example.invalid"}}}\n'
  else
    printf '{"id":2,"result":{"account":{"type":"apiKey"}}}\n'
  fi
  exit 0
fi
echo review-me
exit ${exit}
""")
            } else program.writeText("fixture")
            program.setExecutable(true)
            val commands = mutableListOf<List<String>>()
            val sandbox = object : WorkspaceSandbox {
                override val readsRestricted = offline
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
                    val probe = agent != LocalAgent.CODEX && commands.size == 1
                    val text = when {
                        !probe -> "review-me"
                        agent == LocalAgent.CLAUDE -> """{"loggedIn":$login,"extra":"private"}"""
                        else -> ""
                    }
                    val probeExit = if(agent == LocalAgent.DSH && !login) 2 else 0
                    return SandboxResult(if(probe) probeExit else exit,text,"",false,false,false,true,111L,emptyList(),false)
                }
            }
            var active = assigned
            val catalog = WorkspaceTools({grant.workspace},{},{grant})
            val access = WorkspaceCommandAccess(listOf(WorkspaceCommandMount(draft,true)),emptyList()) {}
            val env = mapOf("REDUCTION_LOCAL_AGENT_PROJECT" to "demo","REDUCTION_${agent.name}_EXE" to program.path)
            val tool = LocalAgentTool.forTicket("demo",draft,sandbox,access,CancelSignal(),{active},{grant},env=env +
                ("REDUCTION_LOCAL_AGENT_PROJECT" to project))
            if(tool!=null) catalog.register(tool,"workspace")
            val listed = "local_agent" in catalog.enabled(listOf("local_agent"))
            assertEquals(assigned && !offline && project=="demo" && grant.permitsGroup("workspace.mutate") &&
                grant.workspace.permitsTool("shell") && grant.workspace.permitsTool("local_agent"), listed)
            if(revoke) active=false
            val args=JSONObject().put("agent",agent.name.lowercase()).put("task","make one change")
            if(inject) args.put("directory",temp.root.path)
            val answer = try { catalog.invokeWithOutcome("local_agent",args) } catch (_: ToolProblem) { null }
            val review = answer?.status==ToolExecution.Status.SUCCEEDED
            assertEquals(listed && !revoke && !inject && login && exit==0,review)
            assertEquals(when {
                !listed || revoke || inject -> 0
                !login -> if(agent == LocalAgent.CODEX) 0 else 1
                else -> if(agent == LocalAgent.CODEX) 1 else 2
            },commands.size)
            if(agent != LocalAgent.CODEX && commands.isNotEmpty()) assertFalse(commands.first().contains("make one change"))
            if(commands.isNotEmpty() && (agent==LocalAgent.CODEX || commands.size==2)) assertEquals("make one change",commands.last().last())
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
            exercise(agent)
            exercise(agent,login=false)
            exercise(agent,exit=7)
        }
        exercise(LocalAgent.CODEX,project="*")
        exercise(LocalAgent.CODEX,offline=true)
        exercise(LocalAgent.CODEX,assigned=false)
        exercise(LocalAgent.CODEX,revoke=true)
        exercise(LocalAgent.CODEX,inject=true)
        exercise(LocalAgent.CODEX,grant=TicketGrant.legacy(WorkspaceGrant()))
        exercise(LocalAgent.CODEX,grant=TicketGrant(WorkspaceGrant(denyTools=setOf("shell")),groups=setOf("workspace.mutate")))
        File("build/local-agent-tool.json").writeText(evidence.toString())
    }
}
