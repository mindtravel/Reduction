package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.workspace.TaskOriginals

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*

/**
 * The Shell's Linux evidence is the sandbox's own exit code and the absence of survivors, not a
 * text receipt. A natural exit, a wall timeout and a cancellation each prove that the command's
 * writes happened (or were prevented) and that the process tree is gone.
 */
class SuperAgentShellExitTest {
    @get:Rule val directory = TemporaryFolder()

    private inner class Fixture : AutoCloseable {
        val workspace = directory.newFolder("workspace")
        val state = directory.newFolder("state")
        val work = directory.newFolder("execution")
        val log = DiagnosticLog(File(state, "diagnostics"), freeSpace = { Long.MAX_VALUE })
        val signal = CancelSignal()
        val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal", workspace,
            { AppSettings(agentDirectories = listOf(AgentDirectory(workspace.path, WorkspacePermission.READ, projectId = "personal"))) },
            CardSources(File(state, "mounts.json")), listOf(state), permissions = { WorkspaceGrant(personal = true) },
            roots = { listOf(workspace.toPath().toRealPath() to false) })
        val shell = WorkspaceFileToolProvider.shell(DesktopRuntime.company, signal, { policy.requireBinding() },
            listOf(workspace, state), state,
            WorkspaceShellInputs(workspace, policy, TaskOriginals(File(state, "objects"), state), JSONObject()),
            { false }, { _, _ -> error("Card CLI was not enabled") }, workingDirectory = work)
            .also { it.diagnostic = log.span("shell-exit", "test", JSONObject().put("executionCallId", "shell-test")) }

        fun run(command: String, timeoutSeconds: Int = 35) =
            shell.executeWithOutcome(JSONObject().put("command", command).put("timeoutSeconds", timeoutSeconds).toString())

        fun event(type: String): JSONObject {
            val events = log.readTrace("shell-exit")
            val row = (0 until events.length()).map(events::getJSONObject).singleOrNull { it.getString("eventType") == type }
                ?: error("missing actual Shell diagnostic $type")
            return JSONObject(log.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        }

        /** Every process that the Shell reported, plus the supervisor, must be gone. */
        fun assertTreeExited() {
            val exit = event("shell.exited")
            assertTrue("the Shell did not confirm the process tree exited", exit.getBoolean("processTreeExited"))
            val pids = listOf(exit.getLong("pid"))
            assertTrue("a process survived: " + pids, pids.none { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) })
        }

        override fun close() { signal.cancel(); log.close() }
    }

    @Test fun naturalExitConfirmsTheLinuxTreeAndPreservesOutput() = Fixture().use { h ->
        val result = h.run("printf ready > " + File(h.work, "started").path + "; /bin/sleep 1; printf result")
        assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
        assertEquals("ready", File(h.work, "started").readText())
        val output = JSONObject(result.text)
        assertEquals("result", output.getString("output"))
        assertEquals(output.getInt("exit"), h.event("shell.exited").getInt("exitCode"))
        h.assertTreeExited()
    }

    @Test fun wallTimeoutReturnsOnlyAfterTheLinuxTreeExits() = Fixture().use { h ->
        val result = h.run("printf ready > " + File(h.work, "started").path + "; printf before-timeout; /bin/sleep 25; printf late > " + File(h.work, "late").path, timeoutSeconds = 2)
        assertEquals(ToolExecution.Status.FAILED, result.status)
        assertEquals("timeout", result.errorCode)
        assertEquals("ready", File(h.work, "started").readText())
        assertEquals("before-timeout", JSONObject(result.text).getString("output"))
        assertFalse(File(h.work, "late").exists())
    }

    @Test fun cancelWaitsForTheRealLinuxSupervisorAndDescendants() = Fixture().use { h ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            val call = pool.submit<ToolExecution> {
                val late = File(h.work, "late")
                val started = File(h.work, "started")
                h.run("/bin/bash -c '/bin/sleep 25; printf late > " + late.path + "' & printf ready > " + started.path + "; wait")
            }
            val started = File(h.work, "started")
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!started.exists() && !call.isDone && System.nanoTime() < until) Thread.sleep(20)
            assertTrue("the sandbox did not write its start marker", started.isFile)
            assertEquals("ready", started.readText())
            h.signal.cancel()
            val failure = assertThrows(ExecutionException::class.java) { call.get(15, TimeUnit.SECONDS) }
            assertTrue(failure.toString(), failure.cause is CancellationException)
            assertFalse(File(h.work, "late").exists())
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
            AgentDirectory(bound.path, WorkspacePermission.WRITE, projectId = "beta"),
            AgentDirectory(primary.path, WorkspacePermission.WRITE, projectId = "personal"),
            AgentDirectory(readOnly.path, WorkspacePermission.READ, projectId = "readonly"),
            AgentDirectory(writable.path, WorkspacePermission.WRITE, projectId = "writable")))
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
            val readOnlySeed = File(readOnly, "seed.txt").path
            val writableCreated = File(writable, "created.txt").path
            val result = shell.executeWithOutcome(JSONObject().put("command", listOf(
                "set -eu",
                "test \"$(cat '$readOnlySeed')\" = seed",
                "if (printf CHANGED > '$readOnlySeed') 2>/dev/null; then exit 7; fi",
                "if rm -f '$readOnlySeed' 2>/dev/null; then exit 8; fi",
                "printf WORKS > '$writableCreated'",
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
}
