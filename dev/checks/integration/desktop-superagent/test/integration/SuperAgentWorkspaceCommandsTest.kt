package com.mindtravel.reduction.checks.desktopsuperagent.integration

import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceCommandRunner

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.app.desktopsuperagent.superagent.desktopCommandAccess
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess

import com.mindtravel.reduction.checks.desktopsuperagent.host.SinglePageSlicer
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.platform.CompanyPlatform

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandFailed

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess



import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentWorkspaceCommands
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceCommandRequest
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkspaceDirectories

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Integration of the SuperAgent command port with the independent native process tool. */
class SuperAgentWorkspaceCommandsTest {
    @get:Rule val temporary=TemporaryFolder()
    private class LinuxPlatform(real: CompanyPlatform, private val gitAvailableValue: Boolean = true) : CompanyPlatform by real {
        override val gitAvailable=gitAvailableValue
        override val windows=false
        override val configDir get()=error("No personal config")
        override val cardProgramDirectory get()=error("No card runtime")
        override val cardPageSlicer: CardPageSlicer = SinglePageSlicer
        override fun localPath(path:String)=File(path)
        override fun python(script:String,useConfiguredReader:Boolean):Process=error("Not used")
        override fun linuxCommand(arguments:List<String>,rootDirectory:Boolean)=arguments
        override fun openFolder(folder:File)=error("Not used")
        override fun copyCardExport(file:File,usePublishedFile:Boolean)=false
    }
    private inner class Fixture(prepareTimeoutMs:Long=600_000, gitAvailable:Boolean=true):AutoCloseable {
        val root=temporary.newFolder("granted")
        val pool=Executors.newCachedThreadPool()
        val records=CopyOnWriteArrayList<WorkspaceCommandResult>()
        val active=AtomicBoolean(true)
        var expected:String?=null
        var mounts=listOf(WorkspaceCommandMount(root,true))
        var excluded=emptyList<File>()
        var environment=emptyMap<String,String>()
        var stagingRoot:File?=null
        val signal=CancelSignal()
        val platform = LinuxPlatform(DesktopRuntime.company,gitAvailable)
        val commands=SuperAgentWorkspaceCommands(pool,{request->
            check(active.get()){"grant revoked"}
            if(request is WorkspaceCommandRequest.Prepare)require(request.command==expected){"Prepare differs from saved setting"}
            WorkspaceCommandAccess(mounts,excluded,environment,stagingRoot){check(active.get()){"grant revoked"}}
        },records::add,platform,workspaceCommandRunner(platform),prepareTimeoutMs=prepareTimeoutMs)
        fun prepare(command:String,env:Map<String,String> = emptyMap()):CompletionStage<Unit> {
            expected=command;return commands.run(command,root.path,env,signal)
        }
        fun git(vararg args:String):String {
            val process=ProcessBuilder(listOf("git")+args).directory(root).redirectErrorStream(true).apply {
                environment()["HOME"]=root.path;environment()["GIT_CONFIG_NOSYSTEM"]="1";environment()["GIT_CONFIG_GLOBAL"]="/dev/null"
            }.start()
            val text=process.inputStream.bufferedReader().readText();assertTrue(process.waitFor(5,TimeUnit.SECONDS));assertEquals(text,0,process.exitValue());return text
        }
        fun initGit(){git("init","--quiet")}
        override fun close(){signal.cancel();pool.shutdown();check(pool.awaitTermination(10,TimeUnit.SECONDS))}
    }
    private fun await(work:CompletionStage<Unit>){work.toCompletableFuture().get(15,TimeUnit.SECONDS)}
    private fun failure(work:CompletionStage<Unit>):Throwable {
        try{await(work);fail("Expected actual command failure")}catch(error:ExecutionException){return error.cause!!}
        error("unreachable")
    }
    private fun waitStarted(file:File,work:CompletionStage<Unit>) {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
        while(!file.exists()&&!work.toCompletableFuture().isDone&&System.nanoTime()<deadline)Thread.sleep(20)
        assertTrue("Worker did not create the startup marker",file.isFile)
    }
    private fun evidence(name:String,h:Fixture,error:Throwable?=null) {
        val folder=System.getProperty("workspaceCommandsEvidence")?.let(::File)?:return
        check(folder.isDirectory||folder.mkdirs())
        val records=h.records.map { r->JSONObject().put("kind",r.kind).put("exitCode",r.exitCode)
            .put("stdout",r.stdout.take(4096)).put("stderr",r.stderr.take(4096))
            .put("stdoutTruncated",r.stdoutTruncated).put("stderrTruncated",r.stderrTruncated)
            .put("cancelled",r.cancelled).put("treeExited",r.processTreeExited)
            .put("supervisorPid",r.supervisorPid).put("pids",JSONArray(r.observedPids))
            .put("aliveAfterCompletion",JSONArray((r.observedPids+r.supervisorPid).filter {
                ProcessHandle.of(it).map{p->p.isAlive}.orElse(false)
            })) }
        File(folder,name+".json").writeText(JSONObject().put("records",JSONArray(records))
            .put("error",error?.javaClass?.name?:JSONObject.NULL).put("message",error?.message?:JSONObject.NULL)
            .put("files",JSONArray(h.root.listFiles().orEmpty().filter{it.isFile}.map{it.name})).toString(2))
    }
    @Test fun prepareUsesApprovedCwdAndExactEnvironmentWhileFilteringCredentials() = Fixture().use { h->
        val value="Unicode 🔬 ' quote \" double\nnext line"
        await(h.prepare("printf '%s' \"\$SAFE_VALUE\" > prepared; printf '%s' \"\${API_TOKEN-unset}\" > credential; pwd",mapOf("SAFE_VALUE" to value,"API_TOKEN" to "must-not-appear")))
        assertEquals(value,File(h.root,"prepared").readText());assertEquals("unset",File(h.root,"credential").readText())
        val record=h.records.single();assertEquals(0,record.exitCode);assertEquals(h.root.canonicalPath,record.stdout.trim());assertTrue(record.processTreeExited)
        evidence("success",h)
    }
    @Test fun prepareUsesTheSameBlockedCommandPolicyAsWorkerShells() = Fixture().use { h ->
        val command="python3 -c 'open(\"executed\", \"w\").write(\"yes\")'"
        val denied=failure(h.prepare(command,mapOf("DSH_SUPERAGENT_BLOCKED_COMMANDS" to "python3")))
        assertTrue(denied is WorkspaceCommandFailed)
        assertFalse(File(h.root,"executed").exists())
        assertTrue(h.records.single().stderr.contains("blocked in this workspace"))
        assertTrue(h.records.single().processTreeExited)
        await(h.prepare(command,mapOf("DSH_SUPERAGENT_BLOCKED_COMMANDS" to "")))
        assertEquals("yes",File(h.root,"executed").readText())
        evidence("blocked-command",h,denied)
    }
    @Test fun commandFailureRetainsActualExitAndBoundedError() = Fixture().use { h->
        val error=failure(h.prepare("printf committed > marker; printf failure >&2; exit 23"))
        assertTrue(error.toString(),error is WorkspaceCommandFailed)
        val result=(error as WorkspaceCommandFailed).result
        assertEquals(23,result.exitCode);assertEquals("failure",result.stderr);assertEquals("committed",File(h.root,"marker").readText())
        evidence("failure",h,error)
    }
    @Test fun aGitLessTicketPreparesAndReachesItsFirstCommandWithoutInitializingGit() = Fixture(gitAvailable=false).use { h->
        val control=Executors.newSingleThreadScheduledExecutor()
        try {
            val ticket=File(h.root,"ticket")
            await(NativeWorkspaceDirectories(h.commands,h.pool,control).prepare(ticket.path,"",emptyMap(),h.signal,5000))
            assertTrue(ticket.isDirectory)
            assertFalse(File(ticket,".git").exists())
            assertFalse(File(h.root,".git").exists())
            assertTrue(h.records.none{it.kind=="verify"})
            await(h.prepare("printf first > first"))
            assertEquals("first",File(h.root,"first").readText())
            assertFalse(File(h.root,".git").exists())
            evidence("git-less-first-command",h)
        } finally { control.shutdownNow();assertTrue(control.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun aGitPresentTicketStillRunsVerification() = Fixture().use { h->
        val control=Executors.newSingleThreadScheduledExecutor()
        try {
            await(NativeWorkspaceDirectories(h.commands,h.pool,control).prepare(File(h.root,"ticket").path,"",emptyMap(),h.signal,5000))
            assertTrue(h.records.any{it.kind=="verify"})
            evidence("git-present-verify",h)
        } finally { control.shutdownNow();assertTrue(control.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun noMatchingGitConfigurationExitOneIsAccepted() = Fixture().use { h->
        h.initGit();await(h.commands.verifyDirectory(h.root.path,h.signal))
        assertEquals(1,h.records.single().exitCode);assertEquals("",h.records.single().stdout)
    }
    @Test fun localCredentialAndExtraHeaderAreRejectedWithoutLeakingValuesInTheError() = Fixture().use { h->
        h.initGit()
        for(name in listOf("credential.helper","http.https://example.invalid/.extraHeader")){
            h.git("config","--local",name,"PRIVATE-VALUE")
            val error=failure(h.commands.verifyDirectory(h.root.path,h.signal))
            assertTrue(error.message.orEmpty().contains(name.lowercase()));assertFalse(error.message.orEmpty().contains("PRIVATE-VALUE"))
            assertTrue(h.records.last().stdout.contains("local\u0000"));h.git("config","--unset-all",name)
        }
    }
    @Test fun worktreeScopeIsRejectedAndGlobalScopeFollowsUpstreamRule() = Fixture().use { h->
        h.initGit();h.git("config","extensions.worktreeConfig","true");h.git("config","--worktree","credential.helper","worktree-secret")
        val denied=failure(h.commands.verifyDirectory(h.root.path,h.signal));assertTrue(denied.message.orEmpty().contains("credential.helper"))
        assertTrue(h.records.last().stdout.contains("worktree\u0000"));h.git("config","--worktree","--unset-all","credential.helper")
        val global=File(h.root,"global.conf").apply{writeText("[credential]\n helper = global-only\n")}
        h.environment=mapOf("GIT_CONFIG_GLOBAL" to global.path)
        await(h.commands.verifyDirectory(h.root.path,h.signal));assertTrue(h.records.last().stdout.contains("global\u0000"))
    }
    @Test fun malformedRepositoryConfigDoesNotBecomeNoMatchSuccess() = Fixture().use { h->
        h.initGit();File(h.root,".git/config").writeText("[unterminated")
        val error=failure(h.commands.verifyDirectory(h.root.path,h.signal))
        assertTrue(error is WorkspaceCommandFailed);assertNotEquals(1,(error as WorkspaceCommandFailed).result.exitCode)
    }
    @Test fun stdoutAndStderrStayBoundedWithoutDeadlockingTheChild() = Fixture().use { h->
        await(h.prepare("python3 -c 'import sys;sys.stdout.write(\"o\"*2097152);sys.stderr.write(\"e\"*131072)'"))
        val record=h.records.single();assertEquals(1 shl 20,record.stdout.length);assertEquals(1 shl 16,record.stderr.length)
        assertTrue(record.stdoutTruncated);assertTrue(record.stderrTruncated);assertTrue(record.processTreeExited)
    }
    @Test fun truncatedGitScopeOutputCannotPassVerification() = Fixture().use { h->
        h.initGit();File(h.root,".git/config").appendText("\n[credential]\n helper = \""+"a".repeat(1_100_000)+"\"\n")
        val error=failure(h.commands.verifyDirectory(h.root.path,h.signal))
        assertTrue(error.message.orEmpty().contains("verification limit"));assertTrue(h.records.single().stdoutTruncated)
    }
    @Test fun mountsStayReadOnlyAndUnapprovedFilesStayOutsideTheNamespace() = Fixture().use { h->
        val secret=temporary.newFile("unapproved.txt").apply{writeText("SENTINEL")}
        val hidden=File(h.root,"hidden.txt").apply{writeText("HIDDEN")}
        h.excluded=listOf(hidden)
        await(h.prepare("test ! -e '"+secret.path+"'; test ! -s hidden.txt; printf yes > checked"))
        h.mounts=listOf(WorkspaceCommandMount(h.root,false))
        val error=failure(h.prepare("printf changed > checked"));assertTrue(error is WorkspaceCommandFailed)
        assertEquals("yes",File(h.root,"checked").readText());assertEquals("SENTINEL",secret.readText())
    }
    @Test fun changedPrepareSettingAndCancelledRequestStartNoProcess() = Fixture().use { h->
        val command="touch never";h.expected="different saved command"
        val denied=failure(h.commands.run(command,h.root.path,emptyMap(),h.signal))
        assertTrue(denied is IllegalArgumentException);evidence("authorization-denied",h,denied)
        h.signal.cancel();assertTrue(failure(h.prepare(command)) is CancellationException)
        assertTrue(h.records.isEmpty());assertFalse(File(h.root,"never").exists())
    }
    @Test fun cancellationWaitsForDetachedChildrenAndPreventsLateWrites() = Fixture().use { h->
        val work=h.prepare("setsid sh -c 'sleep 20; printf late > late' & printf started > started; wait")
        waitStarted(File(h.root,"started"),work);h.signal.cancel()
        val error=failure(work);assertTrue(error.toString(),error is WorkspaceCommandCancelled)
        val result=(error as WorkspaceCommandCancelled).result
        assertTrue(result.observedPids.isNotEmpty());assertTrue(result.processTreeExited);assertFalse(File(h.root,"late").exists())
        assertTrue(result.observedPids.all{ProcessHandle.of(it).map{p->!p.isAlive}.orElse(true)})
        evidence("cancelled",h,error)
    }
    @Test fun prepareTimeoutConfirmsPhysicalExitBeforeCompletion() = Fixture(1_000).use { h->
        val work=h.prepare("printf started > started; sleep 20; printf late > late")
        waitStarted(File(h.root,"started"),work)
        val error=failure(work);assertTrue(error.toString(),error is WorkspaceCommandCancelled)
        val result=(error as WorkspaceCommandCancelled).result
        assertFalse(h.signal.isCancelled);assertTrue(result.cancelled);assertTrue(result.processTreeExited)
        assertTrue(result.observedPids.isNotEmpty());assertFalse(File(h.root,"late").exists())
        assertTrue((result.observedPids+result.supervisorPid).all{ProcessHandle.of(it).map{p->!p.isAlive}.orElse(true)})
        evidence("timeout",h,error)
    }
    @Test fun cancellationGivesTermHandlerTheUpstreamGraceToFinishAndRetainsItsOutput() = Fixture().use { h->
        val work=h.prepare("trap 'printf cleanup > cleanup; printf stopped >&2; exit 0' TERM; printf started > started; while :; do sleep 1; done")
        waitStarted(File(h.root,"started"),work);h.signal.cancel()
        val error=failure(work);assertTrue(error.toString(),error is WorkspaceCommandCancelled)
        assertEquals("cleanup",File(h.root,"cleanup").readText());assertTrue(h.records.single().stderr.contains("stopped"))
        assertTrue(h.records.single().processTreeExited);evidence("term-cleanup",h,error)
    }
    @Test fun commandIgnoringTermIsKilledAfterTheTwoSecondGrace() = Fixture().use { h->
        val work=h.prepare("trap '' TERM; printf started > started; while :; do sleep 1; done")
        waitStarted(File(h.root,"started"),work);val began=System.nanoTime();h.signal.cancel()
        val error=failure(work);val elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began)
        assertTrue(error.toString(),error is WorkspaceCommandCancelled)
        assertTrue("TERM grace was skipped: "+elapsed,elapsed>=1_800);assertTrue("Exit was not bounded: "+elapsed,elapsed<8_000)
        val result=h.records.single();assertTrue(result.processTreeExited)
        assertTrue((result.observedPids+result.supervisorPid).all{ProcessHandle.of(it).map{p->!p.isAlive}.orElse(true)})
        evidence("term-ignored",h,error)
    }
    @Test fun parentCommandExitAlsoReapsRedirectedDetachedChild() = Fixture().use { h->
        await(h.prepare("setsid sh -c 'printf started > started; sleep 20; printf late > late' >/dev/null 2>&1 & while test ! -e started; do sleep 0.01; done; printf completed > completed"))
        val result=h.records.single();assertEquals(0,result.exitCode);assertTrue(result.processTreeExited)
        assertEquals("completed",File(h.root,"completed").readText());assertFalse(File(h.root,"late").exists())
        assertTrue((result.observedPids+result.supervisorPid).all{ProcessHandle.of(it).map{p->!p.isAlive}.orElse(true)})
        evidence("parent-exit",h)
    }
    @Test fun grantRevocationStopsAlreadyRunningWorkAndKeepsTheReason() = Fixture().use { h->
        val work=h.prepare("printf started > started; sleep 20; printf late > late")
        waitStarted(File(h.root,"started"),work);h.active.set(false)
        val error=failure(work);assertEquals("grant revoked",error.message)
        assertTrue(h.records.single().processTreeExited);assertFalse(File(h.root,"late").exists())
    }

    /**
     * A person can authorize a whole home directory, so the broad root also contains the system
     * temp and application data directories. A worker command must still run, while its own
     * staging and the application data stay outside every mount. A read-only broad root containing
     * a writable narrower root and a read-only narrower root must keep their own access.
     */
    @Test fun betaHarnessWithABroadAuthorizedProfileKeepsStagingAndApplicationDataPrivate() {
        val home=temporary.newFolder("broad-profile").canonicalFile
        val data=File(home,"AppData/Local/Reduction-beta").apply{mkdirs()}
        val config=File(home,".config/reduction").apply{mkdirs()}
        val readOnly=File(home,"shared-read-only").apply{mkdirs()}
        val writable=File(home,"shared-writable").apply{mkdirs()}
        File(home,"Temp").mkdirs()
        val secret=File(data,"personal.sqlite3").apply{writeText("APP-DATA-SECRET")}
        val beta=DesktopBetaWorkspace(data)
        beta.prepare(DesktopBetaWorkspace.ID,AppSettings())
        val settings=AppSettings(agentDirectories=listOf(
            AgentDirectory(home.path,false,projectId="home"),
            AgentDirectory(readOnly.path,false,projectId="read-only"),
            AgentDirectory(writable.path,true,projectId="writable")))
        val authorized=WorkspaceAccess.readAll(beta.effectiveSettings(settings)){File(it)}
        val execution=File(beta.stateDirectory,"work").apply{mkdirs()}
        val staging=File(data,"native-runtime/command-staging")
        val otherStaging=File(staging,"another-command/sentinel.txt").apply{parentFile.mkdirs();writeText("STAGING-SENTINEL")}
        val readOnlyFile=File(readOnly,"only.txt").apply{writeText("readable")}
        val access=desktopCommandAccess(
            authorized.map{WorkspaceCommandMount(File(it.root),it.writable)},execution,
            beta.protectedRoots(data,config),staging){}
        assertEquals(emptyList<File>(),access.excluded.filter{execution.toPath().startsWith(it.toPath())})
        val pool=Executors.newSingleThreadExecutor()
        val signal=CancelSignal()
        val records=CopyOnWriteArrayList<WorkspaceCommandResult>()
        val commands=SuperAgentWorkspaceCommands(pool,{access},records::add,LinuxPlatform(DesktopRuntime.company),
            workspaceCommandRunner(LinuxPlatform(DesktopRuntime.company)))
        val environment=mapOf("APP_DATA_FILE" to secret.path,"OTHER_STAGING" to otherStaging.path,
            "READ_ONLY_FILE" to readOnlyFile.path,"NARROW_WRITABLE" to writable.path,
            "READ_ONLY_BROAD" to home.path)
        try {
            commands.run("""
                test ! -e "${'$'}APP_DATA_FILE"
                test ! -e "${'$'}OTHER_STAGING"
                test -f "${'$'}READ_ONLY_FILE"
                printf blocked > "${'$'}READ_ONLY_FILE.new" 2>/dev/null && exit 71 || true
                printf blocked > "${'$'}READ_ONLY_BROAD/broad.txt" 2>/dev/null && exit 72 || true
                printf written > "${'$'}NARROW_WRITABLE/result.txt"
                printf prepared > prepared.txt
            """.trimIndent(),execution.path,environment,signal).toCompletableFuture().get(60,TimeUnit.SECONDS)
        } finally {
            signal.cancel();pool.shutdown();check(pool.awaitTermination(10,TimeUnit.SECONDS))
        }
        assertEquals(0,records.single().exitCode)
        assertEquals("APP-DATA-SECRET",secret.readText())
        assertEquals("STAGING-SENTINEL",otherStaging.readText())
        assertEquals("readable",readOnlyFile.readText())
        assertFalse(File(readOnly,"only.txt.new").exists())
        assertFalse("A read-only broad root stays read-only",File(home,"broad.txt").exists())
        assertEquals("written",File(writable,"result.txt").readText())
        assertEquals("prepared",File(execution,"prepared.txt").readText())
        assertEquals(emptyList<String>(),staging.listFiles().orEmpty().map{it.name}
            .filter{it.startsWith("reduction-command-")})
    }
}
