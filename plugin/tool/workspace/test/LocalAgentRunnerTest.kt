package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.system.exitProcess

/** Emulates the supervisor protocol without invoking an installed model. */
object LocalAgentFixture {
    @JvmStatic fun main(args: Array<String>) {
        readLine() ?: return
        println(File(".").canonicalPath)
        println(args.last())
        when (args.last()) {
            "fail" -> exitProcess(7)
            "wait" -> readLine()
        }
    }
}

private object CodexProgram : LocalAgentProgram {
    override val id = "CODEX"
    override val label = "Codex CLI"
    override fun arguments(task: String) = listOf("exec", "--sandbox", "workspace-write", "--", task)
    override fun check(executable: File): LocalAgentCheck = LocalAgentCheck.Direct { true }
}

class LocalAgentRunnerTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fixture : WorkspaceSandbox {
        override fun commandDirectory(hostDirectory: File) = hostDirectory.path
        override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
        var unknown = false
        var argv = emptyList<String>()
        var timeoutMillis: Long? = null
        override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                         channel: SandboxCardChannel?, stillAuthorized: () -> Unit): SandboxResult {
            this.argv=argv
            timeoutMillis=policy.timeoutMillis
            assertNull(channel)
            assertEquals(listOf(policy.cwd),policy.writableRoots)
            assertTrue(policy.environment.isEmpty())
            val cp = listOf(LocalAgentFixture::class.java,Unit::class.java).joinToString(File.pathSeparator) {
                File(it.protectionDomain.codeSource.location.toURI()).absolutePath
            }
            val sandbox=SupervisedSandbox({
                ProcessBuilder(listOf(argv.first(),"-cp",cp,LocalAgentFixture::class.java.name)+argv.drop(1))
                    .directory(policy.cwd).start()
            },null) { _,_,_->JSONObject() }
            val result=sandbox.run(policy,argv,signal,null,stillAuthorized)
            return if(unknown) result.copy(processTreeExited=false) else result
        }
    }

    @Test fun grantsAndActualExit() {
        val root=temp.newFolder("work space").canonicalFile
        val other=temp.newFolder("other")
        val java=ProcessHandle.current().info().command().get()
        val receipts=JSONArray()
        val access=WorkspaceCommandAccess(listOf(WorkspaceCommandMount(root,true)),emptyList()) {}
        fun run(agent:LocalAgentProgram, expected:LocalAgentState, task:String="hello ; echo 'ok'", folder:File=root,
                account:Boolean=true, stop:Boolean=false, revoke:Boolean=false, unknown:Boolean=false, immediate:Boolean=false,
                unlimited:Boolean=false) {
            val fixture=Fixture().also { it.unknown=unknown }
            val signal=CancelSignal()
            var pid=0L
            val runner=LocalAgentRunner(fixture,folder,access,agent,File(java)) {
                if(stop && pid>0)signal.cancel()
                account && !(revoke && pid>0)
            }
            val result=runner.run(task,signal,if(unlimited) null else if(expected==LocalAgentState.TIMEOUT) 1 else 12) {
                pid=it
                if(immediate) signal.cancel()
            }
            if(unlimited) assertNull(fixture.timeoutMillis)
            val alive=pid>0 && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
            assertFalse(alive)
            assertEquals(expected,result.state)
            if(expected==LocalAgentState.REFUSED)assertTrue(fixture.argv.isEmpty())
            if(expected==LocalAgentState.REVIEW){
                assertEquals(listOf(root.path,task),result.output.trimEnd().lines())
                assertEquals(task,fixture.argv.last())
                assertEquals(1,fixture.argv.count{it==task})
                when(agent.id){
                    "CODEX"->assertEquals(listOf("exec","--sandbox","workspace-write","--"),fixture.argv.drop(1).dropLast(1))
                    "CLAUDE"->assertEquals(listOf("--print","--permission-mode","manual","--"),fixture.argv.drop(1).dropLast(1))
                    "DSH"->assertEquals(listOf("--profile","headless"),fixture.argv.drop(1).dropLast(1))
                }
            }
            receipts.put(JSONObject().put("agent",agent.id).put("state",result.state.name)
                .put("pid",pid).put("alive",alive).put("exit",result.exitCode).put("immediate",immediate))
        }
        val programs: List<LocalAgentProgram> = LocalAgent.entries + CodexProgram
        for(agent in programs){
            run(agent,LocalAgentState.REFUSED,account=false)
            run(agent,LocalAgentState.REFUSED,folder=other)
            run(agent,LocalAgentState.REFUSED,"--profile web")
            run(agent,LocalAgentState.REVIEW)
        }
        run(CodexProgram,LocalAgentState.FAILED,"fail")
        run(LocalAgent.CLAUDE,LocalAgentState.STOPPED,"wait",stop=true)
        run(LocalAgent.CLAUDE,LocalAgentState.UNKNOWN,"wait",immediate=true)
        run(LocalAgent.CLAUDE,LocalAgentState.REVOKED,"wait",revoke=true)
        run(LocalAgent.DSH,LocalAgentState.UNKNOWN,unknown=true)
        run(LocalAgent.DSH,LocalAgentState.TIMEOUT,"wait")
        run(LocalAgent.CLAUDE,LocalAgentState.REVIEW,unlimited=true)
        File("build/local-agent.json").writeText(receipts.toString())
    }
}
