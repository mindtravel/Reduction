package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.settings.AgentDirectory
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.settings.WorkspaceGrant
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.diagnostics.DiagnosticLog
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
        val policy = WorkspaceCardPolicy("personal", workspace,
            { AppSettings(agentDirectories = listOf(AgentDirectory(workspace.path, false, projectId = "personal"))) },
            CardSources(File(state, "mounts.json")), listOf(state), { WorkspaceGrant(personal = true) })
        val shell = WorkspaceBash(signal, { policy.requireBinding(); checkAccess() }, listOf(workspace, state), state,
            WorkspaceShellInputs(workspace, policy, TaskOriginals(File(state, "objects"), state), JSONObject()),
            { false }, ReductionCardCli { _, _ -> error("Card CLI was not enabled") }, workingDirectory = work)
            .also { it.diagnostic = log.context("shell-exit", "test", JSONObject().put("executionCallId", "shell-test")) }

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
            val supervisor = exit.getLong("supervisorLinuxPid")
            assertTrue(observed.length() >= 2)
            val pids = listOf(supervisor) + (0 until observed.length()).map(observed::getLong)
            val command = listOf("/usr/bin/python3", "-I", "-c",
                "from pathlib import Path; import sys; print(' '.join(pid for pid in sys.argv[1:] if (Path('/proc')/pid).exists()))")
            val probe = ProcessBuilder(CompanyHost.platform.linuxCommand(command + pids.map(Long::toString), rootDirectory = true)).start()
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
            h.shell.jobStarted = {}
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

    private fun trace(name: String, edges: List<Pair<String, String>>, evidence: JSONObject) {
        val path = System.getProperty("superagentShellExitEvidence") ?: return
        val root = File(path).apply { mkdirs() }
        File(root, "$name.json").writeText(JSONObject().put("evidence", evidence)
            .put("trace", JSONArray(edges.map { (event, state) -> JSONObject().put("event", event).put("state", state) })).toString(2))
    }
}
