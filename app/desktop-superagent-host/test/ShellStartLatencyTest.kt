package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolMaterials
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellBinding
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Synthetic workspace, synthetic grant; records only stage timings and call counts. */
class ShellStartLatencyTest {
    @get:Rule val folder = TemporaryFolder()

    private class Recorder {
        private val stages = linkedMapOf<String, MutableList<Long>>()
        @Synchronized fun add(stage: String, nanos: Long) { stages.getOrPut(stage) { mutableListOf() }.add(nanos) }
        @Synchronized fun snapshot(): Map<String, List<Long>> = stages.mapValues { it.value.toList() }
    }

    private fun median(values: List<Long>): Double {
        val sorted = values.sorted()
        return sorted[sorted.size / 2] / 1e6
    }

    private fun p95(values: List<Long>): Double {
        val sorted = values.sorted()
        return sorted[(Math.ceil(sorted.size * 0.95).toInt() - 1).coerceAtLeast(0)] / 1e6
    }

    private fun owner(data: File, config: File, platformRoot: File, settings: AppSettings, store: PersonalStore,
                      log: DiagnosticLog): DesktopSuperAgent {
        val platform = TestCompanyPlatform(platformRoot, sandbox = TestCompanyPlatform.processSandbox {
            ProcessBuilder("/bin/sh", "-c", "read line; printf ok").start()
        })
        return DesktopSuperAgent(
            authority = DesktopHostAuthority({ settings }, Any(), TestDesktopPeerAuthority()),
            conversations = DesktopHostConversations(
                TestChatGateway { _, _ -> error("no model in this test") },
                BetaConversationRelay(conversation = { error("no conversation in this test") }),
            ),
            storage = DesktopHostStorage(data, config, store, CardRepository(store, File(data, "card-cache")),
                desktopPublicPrivacy(), CardSources(File(config, "mounts.json"))),
            diagnostics = DesktopHostDiagnostics(log, {}),
            execution = DesktopHostExecution(platform),
        )
    }

    @Test fun shortShellCommandCallsEachValidationOncePerRound() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(user.path, WorkspacePermission.WRITE, projectId = "demo")))
        val log = DiagnosticLog(File(data, "diagnostics"), "shell-start-latency", freeSpace = { Long.MAX_VALUE })
        val owner = owner(data, config, user, settings, store, log)
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val at = "2030-01-01T00:00:00.000Z"
            val execution = File(runtime.config.stateDirectory, "work/sample").apply { mkdirs() }
            val ticketId = "benchmark-ticket"
            val assignmentId = "benchmark-assignment"
            val ticket = Ticket(ticketId, "Sample", "decision",
                Mandate("explicit", "version", emptyMap(), ActorRef("assistant", "person"), "scope"),
                mutableListOf(), mutableListOf(Assignment(assignmentId, "running", at)), mutableListOf(), mutableListOf(), at, at,
                Origin("source", listOf("source")), execution = Execution("sample", execution.path, ""))
            runtime.command { runtime.store.tickets.save(ticket) }.get(5, TimeUnit.SECONDS)
            TicketListStore(File(data, "native-runtime/ticket-workspaces.json"), "ticket-workspaces.json")
                .write(ticketId, listOf("demo"))
            val info = SessionInfo("worker-$ticketId", execution.path, "Sample", SessionRole.worker)
            runtime.sessions.ensure(info).get(5, TimeUnit.SECONDS)
            val host = owner.hostFor(runtime)
            val recorder = Recorder()
            val samples = 41
            val totals = ArrayList<Long>()
            val countSamples = linkedMapOf<String, ArrayList<Int>>()
            var resultOutput = ""

            fun one(index: Int, measured: Boolean) {
                val tools = host.modelHost(runtime).tools(info, CancelSignal())
                val round = Recorder()
                WorkspaceStageProbe.sink = { stage, nanos -> round.add(stage, nanos) }
                val started = System.nanoTime()
                val result = try {
                    tools.execute(ToolCall("call-$index", "shell", JSONObject().put("command", "printf ok").toString()),
                        "execution-$index", "request-$index")
                } finally {
                    WorkspaceStageProbe.sink = null
                }
                val elapsed = System.nanoTime() - started
                assertTrue(result.text, result.succeeded)
                resultOutput = JSONObject(result.text).getString("output")
                if (!measured) return
                totals += elapsed
                for ((stage, values) in round.snapshot()) {
                    values.forEach { recorder.add(stage, it) }
                    countSamples.getOrPut(stage) { ArrayList() }.add(values.size)
                }
                for (stage in listOf("ticket", "checkWorkspace", "resolveBinding", "ticketGrant", "grant.ensure", "entry.load",
                    "shell.access", "shell.mounts", "shell.inputs", "shell.supervisor", "shell.firstOutput")) {
                    if (!countSamples.containsKey(stage)) countSamples[stage] = ArrayList()
                }
            }

            repeat(5) { one(-1 - it, measured = false) }
            WorkspaceStageProbe.sink = null
            for (index in 0 until samples) one(index, measured = true)

            assertEquals("ok", resultOutput)
            func@ for (stage in countSamples.keys) {
                val counts = countSamples.getValue(stage)
                if (counts.isEmpty()) continue
                val merged = recorder.snapshot()[stage].orEmpty()
                println("BENCH_STAGE $stage countMedian=${counts.sorted()[counts.size / 2]} countMax=${counts.maxOrNull() ?: 0} " +
                    "msMedian=${"%.4f".format(java.util.Locale.ROOT, median(merged))} msP95=${"%.4f".format(java.util.Locale.ROOT, p95(merged))} samples=${merged.size}")
            }
            println("BENCH_TOTAL msMedian=${"%.3f".format(java.util.Locale.ROOT, median(totals))} msP95=${"%.3f".format(java.util.Locale.ROOT, p95(totals))} samples=${totals.size}")

            fun maxCount(stage: String) = countSamples.getValue(stage).maxOrNull() ?: 0
            for (stage in listOf("resolveBinding", "checkWorkspace", "ticket", "grant.ensure", "ticketGrant")) {
                assertTrue("$stage samples missing", countSamples.getValue(stage).isNotEmpty())
                assertTrue("$stage called ${maxCount(stage)} times in one short shell call", maxCount(stage) <= 8)
            }
            assertTrue("entry.load called ${maxCount("entry.load")} times in one short shell call", maxCount("entry.load") <= 14)
            for (stage in listOf("shell.access", "shell.mounts", "shell.inputs", "shell.supervisor", "shell.firstOutput")) {
                assertEquals("$stage runs once for one short command", 1, maxCount(stage))
            }
            val maxResolve = maxCount("resolveBinding")
            println("BENCH_ASSERT maxResolveBinding=$maxResolve maxCheckWorkspace=${maxCount("checkWorkspace")} " +
                "maxTicket=${maxCount("ticket")} maxGrantEnsure=${maxCount("grant.ensure")} maxEntryLoad=${maxCount("entry.load")}")

            val traces = log.traceIds()
            val shellEvents = traces.flatMap { traceId ->
                val rows = log.readTrace(traceId)
                (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.getString("eventType").startsWith("shell.") }
            }
            val firstOutput = shellEvents.filter { it.getString("eventType") == "shell.first_output" }
            assertTrue("the host did not record shell.first_output in ${shellEvents.map { it.getString("eventType") }}", firstOutput.isNotEmpty())
            val firstOutputData = JSONObject(log.readEvidence(firstOutput.first().getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertTrue("shell.first_output elapsedNs was negative: $firstOutputData", firstOutputData.getLong("elapsedNs") >= 0)

            val materialRoot = folder.newFolder("material-root")
            val materialObjects = File(materialRoot, "objects").apply { mkdirs() }
            val materialWorkspace = File(materialRoot, "workspace").apply { mkdirs() }
            val materialFile = File(materialWorkspace, "synthetic.txt")
                .apply { writeBytes("synthetic material\n".repeat(256).toByteArray()) }
            val captured = TaskOriginals.captureInput(materialObjects, materialFile.name, materialFile)
            val material = ToolMaterials(File(materialRoot, "unused"), JSONObject().put("sources", JSONArray().put(captured)))
            val materialPolicy = object : WorkspaceFilePolicy {
                override fun requireBinding() {}
                override fun requireFile(file: File) = file
                override fun requireWritable(file: File) = file
                override fun requireSnapshotFile(file: File) {}
                override fun shellBinding() = WorkspaceShellBinding({}, emptyList())
            }
            val inputs = WorkspaceShellInputs(materialWorkspace, materialPolicy,
                TaskOriginals(materialObjects, materialRoot), material.snapshot())
            val materialSamples = ArrayList<Long>()
            repeat(5) { index ->
                val destination = File(materialRoot, "warmup-$index").apply { mkdirs() }
                inputs.copyTo(destination.toPath()) {}
            }
            for (index in 0 until samples) {
                val destination = File(materialRoot, "measured-$index").apply { mkdirs() }
                val started = System.nanoTime()
                inputs.copyTo(destination.toPath()) {}
                materialSamples += System.nanoTime() - started
            }
            assertTrue("synthetic material was not prepared", File(materialRoot, "measured-0/synthetic.txt").length() == materialFile.length())
            println("BENCH_MATERIAL msMedian=${"%.4f".format(java.util.Locale.ROOT, median(materialSamples))} " +
                "msP95=${"%.4f".format(java.util.Locale.ROOT, p95(materialSamples))} samples=${materialSamples.size}")
        } finally {
            WorkspaceStageProbe.sink = null
            owner.close()
        }
    }
}
