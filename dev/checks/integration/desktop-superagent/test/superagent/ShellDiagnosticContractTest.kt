package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceShellTool
import com.mindtravel.reduction.logging.diagnostics.DiagnosticContract
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.runtimeadapter.span
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellBinding
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class ShellDiagnosticContractTest {
    @get:Rule val temporary = TemporaryFolder()

    private enum class Case { NORMAL, NO_TIMEOUT, TIMEOUT, CANCELLED }

    private val policy = object : WorkspaceFilePolicy {
        override fun requireBinding() = Unit
        override fun requireFile(file: File) = file
        override fun requireWritable(file: File) = file
        override fun requireSnapshotFile(file: File) = Unit
        override fun shellBinding() = WorkspaceShellBinding({})
    }

    private fun shell(case: Case, timeoutSeconds: Int?, signal: CancelSignal,
                      log: DiagnosticLog, traceId: String): WorkspaceShellTool {
        val name = case.name.lowercase()
        val work = temporary.newFolder("work-$name").toPath().toRealPath()
        val ticket = temporary.newFolder("ticket-$name")
        val sandbox = object : WorkspaceSandbox {
            override fun commandDirectory(hostDirectory: File) = hostDirectory.path
            override fun reconcile(authorized: List<com.mindtravel.reduction.runtime.workspace.AuthorizedRoot>,
                                   protectedRoots: List<File>) = Unit
            override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                             channel: SandboxCardChannel?, stillAuthorized: () -> Unit): SandboxResult {
                stillAuthorized()
                policy.onSupervisorStarted?.invoke(4242L)
                if (case == Case.CANCELLED) signal.cancel()
                val stopped = case == Case.TIMEOUT || case == Case.CANCELLED
                return SandboxResult(if (case == Case.TIMEOUT) 124 else 0, "out\n", "err\n", false, false,
                    stopped, true, 4242L, listOf(4242L), case == Case.TIMEOUT)
            }
        }
        val bash = WorkspaceFileToolProvider.shell(
            platform = DesktopRuntime.company,
            cancellation = signal,
            checkAccess = {},
            privateRoots = emptyList(),
            ticketFolder = ticket,
            originals = WorkspaceShellInputs(work.toFile(), policy, TaskOriginals(temporary.newFolder("objects-$name"), ticket), JSONObject()),
            cardsAvailable = { false },
            cardCall = { _, _ -> error("unused") },
            workingDirectory = work.toFile(),
            sandbox = sandbox,
        )
        if (case == Case.NO_TIMEOUT || case == Case.CANCELLED) bash.processStarted = {}
        bash.diagnostic = log.span(traceId, "workspace", JSONObject().put("executionCallId", "call-" + case.name.lowercase()))
        return bash
    }

    @Test fun productionShellEventsPassTheContractForNormalNoTimeoutTimeoutAndCancellation() {
        for (case in Case.entries) {
            val log = DiagnosticLog(temporary.newFolder("diagnostics-" + case.name.lowercase()), "fixture", freeSpace = { Long.MAX_VALUE })
            val signal = CancelSignal()
            val traceId = "shell-" + case.name.lowercase()
            val bash = shell(case, if (case == Case.NORMAL) 12 else if (case == Case.TIMEOUT) 3 else null, signal, log, traceId)
            val arguments = JSONObject().put("command", "echo ok")
            if (case == Case.NORMAL) arguments.put("timeoutSeconds", 12)
            if (case == Case.TIMEOUT) arguments.put("timeoutSeconds", 3)
            val result = if (case == Case.CANCELLED) {
                assertThrows(CancellationException::class.java) { bash.executeWithOutcome(arguments.toString()) }
                null
            } else bash.executeWithOutcome(arguments.toString())
            when (case) {
                Case.TIMEOUT -> {
                    assertNotNull(result)
                    assertEquals(ToolExecution.Status.FAILED, result!!.status)
                    assertEquals("timeout", result.errorCode)
                }
                Case.CANCELLED -> Unit
                else -> assertEquals(ToolExecution.Status.SUCCEEDED, result!!.status)
            }
            var launch = 0
            var exit = 0
            val rows = log.readTrace(traceId)
            assertTrue("$case emitted no shell events", rows.length() >= 2)
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val type = row.getString("eventType")
                val data = JSONObject(log.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
                val issues = DiagnosticContract.validateEvent(type, data, row.getJSONObject("businessRefs"), row.getString("outcome"))
                assertEquals("$case $type: $issues", 0, issues.length())
                assertEquals("$case $type stored contract issues", 0, row.getJSONArray("contractIssues").length())
                if (type == "shell.launch.requested") {
                    launch++
                    if (case == Case.NORMAL) assertEquals(12, data.getInt("timeoutSeconds"))
                    else if (case == Case.TIMEOUT) assertEquals(3, data.getInt("timeoutSeconds"))
                    else assertTrue("$case timeoutSeconds must be null", data.isNull("timeoutSeconds"))
                }
                if (type == "shell.exited") {
                    exit++
                    assertEquals(case == Case.TIMEOUT, data.getBoolean("timedOut"))
                }
            }
            assertEquals("$case launch events", 1, launch)
            assertEquals("$case exit events", 1, exit)
            log.close()
        }
    }

    @Test fun contractStillRejectsUnknownEventsAndInvalidShellFields() {
        val refs = JSONObject().put("executionCallId", "call-1")
        val unknown = DiagnosticContract.validateEvent("shell.unregistered", JSONObject(), refs, "")
        assertEquals("unknown_event", unknown.getJSONObject(0).getString("code"))
        fun fieldIssues(type: String, data: JSONObject) = DiagnosticContract.validateEvent(type, data, refs, "")
            .let { issues -> (0 until issues.length()).map { issues.getJSONObject(it).getString("field") } }
        assertTrue("data.timedOut" in fieldIssues("shell.exited", JSONObject().put("exitCode", 0)))
        assertTrue("data.timeoutSeconds" in fieldIssues("shell.launch.requested",
            JSONObject().put("command", "echo ok").put("cwd", "/tmp").put("timeoutSeconds", "35")))
        assertTrue("data.timeoutSeconds" in fieldIssues("shell.launch.requested",
            JSONObject().put("command", "echo ok").put("cwd", "/tmp")))
        assertTrue(fieldIssues("shell.launch.requested",
            JSONObject().put("command", "echo ok").put("cwd", "/tmp").put("timeoutSeconds", JSONObject.NULL)).isEmpty())
    }
}
