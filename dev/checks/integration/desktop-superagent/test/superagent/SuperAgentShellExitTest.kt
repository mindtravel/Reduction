package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import com.mindtravel.reduction.runtime.workspace.TaskOriginals

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class SuperAgentShellExitTest {
    @get:Rule val directory = TemporaryFolder()

    private inner class Fixture(checkAccess: () -> Unit = {}) : AutoCloseable {
        val workspace = directory.newFolder("workspace")
        val state = directory.newFolder("state")
        val work = directory.newFolder("execution")
        val log = DiagnosticLog(File(state, "diagnostics"), freeSpace = { Long.MAX_VALUE })
        val signal = CancelSignal()
        val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal", workspace,
            { AppSettings(agentDirectories = listOf(AgentDirectory(workspace.path, false, projectId = "personal"))) },
            CardSources(File(state, "mounts.json")), listOf(state), permissions = { WorkspaceGrant(personal = true) },
            roots = { listOf(workspace.toPath().toRealPath() to false) })
        val shell = WorkspaceFileToolProvider.shell(DesktopRuntime.company, signal, { policy.requireBinding(); checkAccess() }, listOf(workspace, state), state,
            WorkspaceShellInputs(workspace, policy, TaskOriginals(File(state, "objects"), state), JSONObject()),
            { false }, { _, _ -> error("Card CLI was not enabled") }, workingDirectory = work)
            .also { it.diagnostic = log.span("shell-exit", "test", JSONObject().put("executionCallId", "shell-test")) }

        fun run(command: String, timeoutSeconds: Int = 35) =
            shell.executeWithOutcome(JSONObject().put("command", command).put("timeoutSeconds", timeoutSeconds).toString())

        fun event(type: String): JSONObject {
            val events = log.readTrace("shell-exit")
            val row = (0 until events.length()).map(events::getJSONObject).singleOrNull { it.getString("eventType") == type }
                ?: error("SB01–SB04: missing actual Shell diagnostic $type")
            return JSONObject(log.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        }

        fun hasEvent(type: String): Boolean {
            val events = log.readTrace("shell-exit")
            return (0 until events.length()).any { events.getJSONObject(it).optString("eventType") == type }
        }

        fun confirmLinuxExit(): JSONObject {
            val exit = event("shell.exited")
            assertTrue("SB02/SB04: no Linux process-tree receipt was read", exit.optBoolean("processTreeExited"))
            assertTrue(exit.getBoolean("outputReaderStopped"))
            val observed = exit.getJSONArray("observedLinuxPids")
            assertTrue(observed.length() >= 2)
            return verifyRecordedPids(exit)
        }

        fun verifyRecordedPids(exit: JSONObject): JSONObject {
            val observed = exit.optJSONArray("observedLinuxPids") ?: JSONArray()
            val pids = listOf(exit.getLong("supervisorLinuxPid")) + (0 until observed.length()).map(observed::getLong)
            val command = listOf("/usr/bin/python3", "-I", "-c",
                "from pathlib import Path; import sys; print(' '.join(pid for pid in sys.argv[1:] if (Path('/proc')/pid).exists()))")
            val probe = ProcessBuilder(DesktopRuntime.linuxCompany.linuxCommand(command + pids.map(Long::toString), rootDirectory = true)).start()
            try {
                assertTrue(probe.waitFor(10, TimeUnit.SECONDS))
                assertEquals(0, probe.exitValue())
                val remaining = probe.inputStream.bufferedReader().readText().trim()
                assertEquals("SB02/SB04: an observed Linux process survived the receipt", "", remaining)
                exit.put("remainingLinuxPids", JSONArray(remaining.split(' ').filter(String::isNotEmpty).map(String::toLong)))
            } finally {
                if (probe.isAlive) probe.destroyForcibly().waitFor()
            }
            return exit
        }

        override fun close() { signal.cancel(); log.close() }
    }

    @Test fun naturalExitConfirmsTheLinuxTreeAndPreservesOutput() = Fixture().use { h ->
        val result = h.run("printf ready > /work/started; /bin/sleep 1; printf result")
        assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
        val started = File(h.work, "started").readText()
        assertEquals("ready", started)
        val output = JSONObject(result.text)
        assertEquals("result", output.getString("output"))
        val exit = h.confirmLinuxExit()
        assertEquals(output.getInt("exit"), exit.getInt("exitCode"))
        trace("natural", listOf("SB01" to "Running", "SB02" to "Exited"),
            JSONObject().put("started", started).put("ready", h.event("shell.sandbox.ready")).put("output", output).put("exit", exit))
    }

    @Test fun naturalExitDoesNotInterruptAnInFlightAuthorizationCheck() {
        val checking = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        val checked = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        Fixture {
            if (Thread.currentThread().name == "card-bash-lease") {
                checking.countDown()
                try {
                    check(releaseCheck.await(15, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    interrupted.set(true)
                    throw ClosedByInterruptException()
                } finally {
                    checked.countDown()
                }
            }
        }.use { h ->
            h.shell.processStarted = {}
            val pool = Executors.newSingleThreadExecutor()
            try {
                val call = pool.submit<ToolExecution> {
                    h.run("while [ ! -f /work/finish ]; do /bin/sleep 0.05; done; printf result")
                }
                assertTrue("SB01: the supervisor did not start the authorization check", checking.await(10, TimeUnit.SECONDS))
                File(h.work, "finish").writeText("finish")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!call.isDone && !h.hasEvent("shell.exited") && System.nanoTime() < deadline) Thread.sleep(20)
                assertTrue("SB02: no actual Shell exit was recorded", h.hasEvent("shell.exited"))
                releaseCheck.countDown()
                assertTrue("SB02: the authorization check did not settle", checked.await(5, TimeUnit.SECONDS))
                assertFalse("SB02: process exit interrupted a live authorization check", interrupted.get())
                val result = call.get(5, TimeUnit.SECONDS)
                assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
                assertEquals("result", JSONObject(result.text).getString("output"))
                assertTrue(h.event("shell.exited").getBoolean("processTreeExited"))
            } finally {
                releaseCheck.countDown()
                h.signal.cancel()
                pool.shutdown()
                assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun wallTimeoutReturnsOnlyAfterTheLinuxTreeExits() = Fixture().use { h ->
        val result = h.run("printf ready > /work/started; printf before-timeout; /bin/sleep 25; printf late > /work/late", timeoutSeconds = 2)
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("timeout", result.errorCode)
        val started = File(h.work, "started").readText()
        assertEquals("ready", started)
        val output = JSONObject(result.text)
        assertEquals("before-timeout", output.getString("output"))
        val exit = h.confirmLinuxExit()
        assertTrue(exit.getBoolean("timedOut"))
        assertEquals(124, exit.getInt("exitCode"))
        assertEquals(output.getInt("exit"), exit.getInt("exitCode"))
        val late = File(h.work, "late").exists()
        assertFalse(late)
        trace("timeout", listOf("SB01" to "Running", "SB02" to "Exited"),
            JSONObject().put("started", started).put("ready", h.event("shell.sandbox.ready"))
                .put("output", output).put("exit", exit).put("lateFileExists", late))
    }

    @Test fun cancelWaitsForTheRealLinuxSupervisorAndDescendants() = Fixture().use { h ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            val call = pool.submit<ToolExecution> {
                h.run("/bin/bash -c '/bin/sleep 25; printf late > /work/late' & printf ready > /work/started; wait")
            }
            val started = File(h.work, "started")
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!started.exists() && !call.isDone && System.nanoTime() < until) Thread.sleep(20)
            assertTrue("SB01: the sandbox did not write its start marker", started.isFile)
            assertEquals("ready", started.readText())
            h.signal.cancel()
            val failure = assertThrows(ExecutionException::class.java) { call.get(15, TimeUnit.SECONDS) }
            assertTrue(failure.toString(), failure.cause is CancellationException)
            val stop = h.event("shell.stop.requested")
            val exit = h.confirmLinuxExit()
            assertTrue(exit.getBoolean("cancelRequested"))
            val late = File(h.work, "late").exists()
            assertFalse(late)
            trace("cancel", listOf("SB01" to "Running", "SB03" to "Stopping", "SB04" to "Exited"),
                JSONObject().put("started", started.readText()).put("ready", h.event("shell.sandbox.ready"))
                    .put("stop", stop).put("exit", exit).put("lateFileExists", late))
        } finally {
            h.signal.cancel()
            pool.shutdown()
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS))
        }
    }

    @Test fun readOnlyAdditionalRootRejectsWritesWhileTheWritableRootAcceptsThem() {
        val primary = directory.newFolder("mount-primary").canonicalFile
        val readOnly = directory.newFolder("mount-readonly").canonicalFile
        val writable = directory.newFolder("mount-writable").canonicalFile
        File(readOnly, "seed.txt").writeText("seed")
        val state = directory.newFolder("mount-state")
        val bound = File(state, "beta/workspace").apply { mkdirs() }.canonicalFile
        val work = directory.newFolder("mount-work")
        val signal = CancelSignal()
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(bound.path, true, projectId = "beta"),
            AgentDirectory(primary.path, true, projectId = "personal"),
            AgentDirectory(readOnly.path, false, projectId = "readonly"),
            AgentDirectory(writable.path, true, projectId = "writable")))
        val policy = WorkspaceCardPolicy(DesktopRuntime.company, "beta", bound, { settings },
            CardSources(File(state, "mounts.json")), listOf(state), { WorkspaceGrant(personal = true) }, null,
            roots = {
                listOf(
                    bound.toPath().toRealPath() to true,
                    primary.toPath().toRealPath() to true,
                    readOnly.toPath().toRealPath() to false,
                    writable.toPath().toRealPath() to true
                )
            })
        val shell = WorkspaceFileToolProvider.shell(DesktopRuntime.company, signal, { policy.requireBinding() },
            listOf(primary, state), state,
            WorkspaceShellInputs(primary, policy, TaskOriginals(File(state, "objects"), state), JSONObject(),
                workspaces = { listOf("personal", "readonly", "writable") }),
            { false }, { _, _ -> error("Card CLI was not enabled") }, workingDirectory = work)
        try {
            val result = shell.executeWithOutcome(JSONObject().put("command", listOf(
                "set -eu",
                "test \"$(cat /workspace-also/readonly/seed.txt)\" = seed",
                "if (printf CHANGED > /workspace-also/readonly/seed.txt) 2>/dev/null; then exit 7; fi",
                "printf WORKS > /workspace-also/writable/created.txt",
                "printf MOUNT_OK"
            ).joinToString("\n")).toString())
            assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
            assertEquals("MOUNT_OK", JSONObject(result.text).getString("output"))
            assertEquals("seed", File(readOnly, "seed.txt").readText())
            assertEquals("WORKS", File(writable, "created.txt").readText())
        } finally {
            signal.cancel()
        }
    }

    private fun Fixture.protocolFailure(mode: String): Pair<com.mindtravel.reduction.runtime.loading.tool.ToolProblem, JSONObject> {
        val encoder = java.util.Base64.getEncoder()
        val production = requireNotNull(WorkspaceFileToolProvider::class.java.getResourceAsStream("/workspace-supervisor.py")).use { encoder.encodeToString(it.readBytes()) }
        // The observer owns a disposable real supervisor. It can suppress a receipt but never invent one.
        val observer = """
            import base64,json,os,subprocess,sys
            from pathlib import Path
            data=json.loads(sys.stdin.buffer.readline())
            work=data['work']
            if not os.path.isabs(work):work=subprocess.check_output(['/usr/bin/wslpath','-a',work],text=True).strip()
            if '$mode' not in ('missingExit','malformedExit'):data['work']=str(Path(work)/'absent-directory')
            child=subprocess.Popen([sys.executable,'-I','-c',"import base64;exec(base64.b64decode('$production'))"],stdin=subprocess.PIPE,stdout=subprocess.PIPE)
            child.stdin.write((json.dumps(data)+'\n').encode());child.stdin.flush()
            for line in child.stdout:
                tag,_,tail=line.partition(b' ')
                if tag in (b'NOT_STARTED',b'EXIT'):
                    token,_,record=tail.partition(b' ')
                    assert token.decode()==data['exitToken']
                    Path(work,'observed-receipt.json').write_text(json.dumps(dict(type=tag.decode(),receipt=json.loads(record))))
                    if '$mode'=='malformedExit':
                        sys.stdout.buffer.write(b'EXIT '+token+b' {"timedOut":false}\n')
                        sys.stdout.buffer.flush()
                    if '$mode'!='preflight':continue
                sys.stdout.buffer.write(line);sys.stdout.buffer.flush()
            child.stdin.close();status=child.wait();sys.exit(status if '$mode'=='preflight' else 125)
        """.trimIndent()
        val encoded = encoder.encodeToString(observer.toByteArray(Charsets.UTF_8))
        val supervisor = WorkspaceCommandSupervisor {
            DesktopRuntime.linuxCompany.startLinuxWorkspaceScope("import base64;exec(base64.b64decode('$encoded'))")
        }
        val sandboxStarted = AtomicBoolean()
        val stopUnconfirmed = AtomicBoolean()
        val probe = WorkspaceFileToolProvider.shell(DesktopRuntime.company, signal, policy::requireBinding, listOf(workspace,state), state,
            WorkspaceShellInputs(workspace, policy, TaskOriginals(File(state,"objects"),state),JSONObject()),
            { false },{ _, _ -> error("Unexpected RPC") },workingDirectory=work,onUnconfirmedStop={stopUnconfirmed.set(true)},supervisor=supervisor)
        probe.processStarted = { sandboxStarted.set(true) }
        probe.diagnostic=log.span("shell-exit","test",JSONObject().put("executionCallId","shell-test"))
        val error=assertThrows(com.mindtravel.reduction.runtime.loading.tool.ToolProblem::class.java) {
            probe.executeWithOutcome(JSONObject().put("command","printf ran > /work/executed; /bin/sleep 0.2").toString())
        }
        assertEquals(mode in setOf("missingExit","malformedExit"),sandboxStarted.get())
        assertEquals(mode != "preflight",stopUnconfirmed.get())
        val observation = JSONObject(File(work,"observed-receipt.json").readText())
        verifyRecordedPids(observation.getJSONObject("receipt"))
        return error to observation
    }

    @Test fun preflightRejectionProvesTheWorkerWasNeverSpawned() = Fixture().use { h ->
        val (error,observed)=h.protocolFailure("preflight")
        assertEquals("executor_unavailable",error.code)
        assertEquals("Sandbox directory unavailable",error.message)
        assertEquals("work",observed.getJSONObject("receipt").getString("directoryField"))
        assertEquals("NOT_STARTED",observed.getString("type"))
        val event=h.event("shell.launch.rejected")
        assertEquals(125,event.getInt("exitCode"))
        assertFalse(event.getBoolean("workerStarted"));assertFalse(event.getBoolean("sandboxReady"))
        assertFalse(event.has("processTreeExited"));assertFalse(h.hasEvent("shell.stop.unconfirmed"))
        assertFalse(File(h.work,"executed").exists())
        trace("preflight",listOf("SB05" to "NotStarted"),JSONObject().put("event",event).put("independent",observed))
    }

    @Test fun missingPreflightReceiptKeepsSameExit125Unknown() = Fixture().use { h ->
        val (error,observed)=h.protocolFailure("missingPreflight")
        assertEquals("NOT_STARTED",observed.getString("type"))
        assertEquals("stop_unconfirmed",error.code)
        val event=h.event("shell.stop.unconfirmed")
        assertEquals(125,event.getInt("exitCode"));assertTrue(event.isNull("workerStarted"))
        assertFalse(event.getBoolean("processTreeExited"));assertFalse(h.hasEvent("shell.launch.rejected"))
        assertFalse(File(h.work,"executed").exists())
        trace("missing-preflight",listOf("SB06" to "Unknown"),JSONObject().put("event",event).put("independent",observed))
    }

    @Test fun missingReceiptAfterReadyDoesNotCertifyARealWorkerExit() = Fixture().use { h ->
        val (error,observed)=h.protocolFailure("missingExit")
        assertEquals("EXIT",observed.getString("type"))
        assertEquals("ran",File(h.work,"executed").readText())
        assertEquals("stop_unconfirmed",error.code)
        val event=h.event("shell.stop.unconfirmed")
        assertEquals(125,event.getInt("exitCode"));assertTrue(event.getBoolean("workerStarted"))
        assertTrue(event.getBoolean("sandboxReady"));assertFalse(event.getBoolean("processTreeExited"))
        assertFalse(h.hasEvent("shell.exited"));assertFalse(h.hasEvent("shell.launch.rejected"))
        trace("missing-exit",listOf("SB01" to "Running","SB07" to "Unknown"),
            JSONObject().put("event",event).put("independent",observed).put("marker","ran"))
    }

    @Test fun partialTerminalPayloadCannotCertifyExitEvenWithAMatchingToken() = Fixture().use { h ->
        val (error,observed) = h.protocolFailure("malformedExit")
        assertEquals("stop_unconfirmed",error.code)
        assertEquals("ran",File(h.work,"executed").readText())
        assertEquals("EXIT",observed.getString("type"))
        assertFalse(h.event("shell.stop.unconfirmed").getBoolean("processTreeExited"))
        assertFalse(h.hasEvent("shell.exited"))
    }

    private fun trace(name: String, edges: List<Pair<String, String>>, evidence: JSONObject) {
        val path = System.getProperty("superagentShellExitEvidence") ?: return
        val root = File(path).apply { mkdirs() }
        File(root, "$name.json").writeText(JSONObject().put("evidence", evidence)
            .put("trace", JSONArray(edges.map { (event, state) -> JSONObject().put("event", event).put("state", state) })).toString(2))
    }
}
