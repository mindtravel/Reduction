package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.legacy.core.tools.AgentRunMonitor
import com.mindtravel.reduction.legacy.core.tools.AgentRuns
import com.mindtravel.reduction.legacy.core.tools.AgentWorkflow

import com.mindtravel.reduction.runtime.execution.StaffExecutionReceipt
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.runtime.execution.StaffExecutor
import com.mindtravel.reduction.runtime.execution.StaffExecutorRoute
import com.mindtravel.reduction.harness.DispatchPhase
import com.mindtravel.reduction.model.chat.ChatImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentRunMonitorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun monitorsExistingRunAndPersistsOneTerminalDelivery() {
        val file = temporary.root.resolve("agent-runs.json")
        val ledger = testAgentRuns(file)
        val workflow = AgentWorkflow()
        val launcher = FixtureLauncher()
        val settings = AppSettings()
        val monitor = AgentRunMonitor({ launcher },
            { error("Unexpected workspace operation") }, ledger, workflow)

        monitor.poll(settings)
        monitor.poll(settings)
        assertEquals(0, launcher.polls)
        assertTrue(ledger.all().isEmpty())

        val run = ledger.add("existing-run", "notes", "/work/notes", "Verify the report",
            phase = DispatchPhase.Observed, executorRoute = launcher.route)
        monitor.poll(settings)
        assertFalse(run.finished)
        assertEquals(1, launcher.polls)
        assertEquals(1, ledger.events.transcript(run.number).getJSONArray("events").length())
        assertEquals(0L, run.deliveryRevision)

        val image = ChatImage("proof.png", "image/png", "QUJD")
        launcher.next = StaffExecutionReceipt.Progress(
            state = StaffExecutionReceipt.State.DONE,
            exitCode = 0,
            said = "",
            steps = emptyList(),
            errors = emptyList(),
            returned = "Verified",
            resultFile = "Original report",
            images = listOf(image),
            toolEvidence = mapOf("tool/read" to "verified input"),
            sourceEvents = listOf("started", "finished")
        )
        monitor.poll(settings)
        assertEquals(2, launcher.polls)
        assertEquals(AgentRuns.REVIEW, run.outcome)
        assertEquals(1L, run.deliveryRevision)

        val version = ledger.changeVersion
        repeat(3) { monitor.poll(settings) }
        assertEquals(2, launcher.polls)
        assertEquals(version, ledger.changeVersion)
        val restored = testAgentRuns(file)
        val delivery = requireNotNull(restored.find(run.number))
        assertEquals(1L, delivery.deliveryRevision)
        assertEquals("Original report", delivery.submittedReport)
        assertEquals("verified input", delivery.evidenceRefs["tool/read"])
        assertEquals(listOf(image), delivery.deliveryImages)
        val events = restored.events.transcript(run.number)
        assertTrue(events.getBoolean("terminal"))
        val entries = events.getJSONArray("events")
        val artifact = (0 until entries.length()).single { entries.getJSONObject(it).getString("kind") == "artifact" }
        assertEquals(image, restored.events.artifact(run.number, artifact + 1))
    }

    @Test fun workspaceChangesWaitForTheOriginalExecutorAndLeaveOtherWorkRunning() {
        val ledger = testAgentRuns(temporary.root.resolve("leases.json"))
        val first = com.mindtravel.reduction.runtime.permissions.grants.AgentDirectory("/work/first", true, projectId = "first")
        val other = first.copy(path = "/work/other", projectId = "other")
        val current = AppSettings(agentDirectories = listOf(first, other), opencodeEnabled = true)
        val proposed = current.copy(agentDirectories = listOf(first.copy(path = "/work/rebound"), other))
        val original = ledger.add("first-run", "first", first.path, "Read original workspace", phase = DispatchPhase.Observed)
        val unaffected = ledger.add("other-run", "other", other.path, "Read other workspace", phase = DispatchPhase.Observed)
        val launcher = FixtureLauncher()
        val monitor = AgentRunMonitor({ launcher }, { error("checkout") }, ledger, AgentWorkflow())
        var saved = false
        assertTrue(runCatching { monitor.updatePermissions(current, proposed) { saved = true } }.isFailure)
        assertFalse(saved)
        assertFalse(original.finished)
        launcher.confirm = { folder, id -> assertEquals(first.path, folder); assertEquals("first-run", id); true }
        monitor.updatePermissions(current, proposed) { saved = true }
        assertTrue(saved)
        assertEquals(AgentRuns.STOPPED, original.outcome)
        assertFalse(unaffected.finished)
    }

    @Test fun workspaceChangesRequireTerminalStatusWhenTheOriginalExecutorDidNotStopTheRun() {
        val ledger = testAgentRuns(temporary.root.resolve("leases.json"))
        val directory = com.mindtravel.reduction.runtime.permissions.grants.AgentDirectory("/work/first", true, projectId = "first")
        val current = AppSettings(agentDirectories = listOf(directory), opencodeEnabled = true)
        val proposed = current.copy(opencodeEnabled = false)
        val launcher = FixtureLauncher("first-run")
        val run = ledger.add("first-run", "first", directory.path, "Read original workspace",
            phase = DispatchPhase.Observed, executorRoute = launcher.route)
        launcher.confirm = { folder, id ->
            assertEquals(directory.path, folder)
            assertEquals(run.launcherId, id)
            false
        }
        val monitor = AgentRunMonitor({ launcher }, { error("Unexpected workspace operation") }, ledger, AgentWorkflow())
        var saves = 0

        for (state in listOf(StaffExecutionReceipt.State.RUNNING, StaffExecutionReceipt.State.LOST)) {
            launcher.next = StaffExecutionReceipt.Progress(state, null, "", emptyList(), emptyList())
            val failure = runCatching { monitor.updatePermissions(current, proposed) { saves++ } }.exceptionOrNull()
            assertEquals("原执行器尚未确认任务已结束，无法保存工作区授权", failure?.message)
            assertEquals(0, saves)
            assertFalse(run.finished)
        }

        launcher.next = StaffExecutionReceipt.Progress(StaffExecutionReceipt.State.DONE, 0, "", emptyList(), emptyList(), resultFile = "Original result")
        monitor.updatePermissions(current, proposed) { saves++ }
        assertEquals(1, saves)
        assertEquals(3, launcher.polls)
        assertFalse(run.finished)
        monitor.poll(proposed)
        assertEquals(AgentRuns.REVIEW, run.outcome)
        assertEquals("Original result", run.submittedReport)
    }

    @Test fun interruptionWithoutAnExitReceiptCannotConfirmTermination() {
        assertFalse(StaffExecutionReceipt.parse("STATE interrupted").terminationConfirmed)
        val signalled = StaffExecutionReceipt.parse("STATE interrupted 143")
        assertEquals(StaffExecutionReceipt.State.LOST, signalled.state)
        assertEquals(143, signalled.exitCode)
        assertTrue(signalled.terminationConfirmed)
        assertTrue(StaffExecutionReceipt.parse("STATE cancelled").terminationConfirmed)
    }

    private class FixtureLauncher(private val expectedId: String = "existing-run") : StaffExecutor {
        var confirm: (String, String) -> Boolean = { _, _ -> error("Stop has not been confirmed") }
        override val route = StaffExecutorRoute.bind("fixture", "native")
        var polls = 0
        var next = StaffExecutionReceipt.Progress(StaffExecutionReceipt.State.RUNNING, null, "", emptyList(), emptyList(),
            sourceEvents = listOf("started"))


        override fun projectWorkspace(script: String, request: org.json.JSONObject): String =
            error("Unexpected workspace operation")

        override fun progress(folder: String, id: String): StaffExecutionReceipt.Progress {
            assertEquals(expectedId, id)
            polls++
            return next
        }

        override fun stop(folder: String, id: String): Boolean = confirm(folder, id)
    }

}
