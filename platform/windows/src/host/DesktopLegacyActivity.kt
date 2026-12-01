package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.feature.chat.model.tools.AgentActivity
import com.mindtravel.reduction.feature.chat.model.tools.AgentRuns
import com.mindtravel.reduction.feature.chat.model.tools.AgentWorkflow
import com.mindtravel.reduction.feature.chat.model.tools.AgentRunMonitor
import com.mindtravel.reduction.core.tool.SshStaffExecutor
import com.mindtravel.reduction.hardware.pc.PcProfile
import org.json.JSONObject
import java.io.File
import com.mindtravel.reduction.feature.chat.model.tools.ActivityTarget

internal class DesktopLegacyActivity(private val data: File, private val resourceText: (String) -> String) {
    val agentRuns = run {
        val database = File(data, "harness.sqlite3")
        check(database.isFile || !File(data, "agent-runs.json").exists()) { "旧任务账本须先离线转换；原件未修改" }
        AgentRuns(com.mindtravel.reduction.core.journal.RunLedgerDatabase(JdbcLedger(database)), File(data, "agent-runs.json.events"))
    }.also { ledger ->
        ledger.reconcileReviewReceipts { review ->
            if (!review.launcherId.matches(Regex("(attempt|win)-[a-f0-9-]{36}"))) return@reconcileReviewReceipts false
            val dir = File(data, "native-agent-runs/${review.launcherId}")
            runCatching {
                check(File(dir, "exit").readText().trim() == "0")
                val final = File(dir, "final-reply.md").readText().trim().replace("\r\n", "\n")
                val last = File(dir, "events").useLines { lines -> lines.mapNotNull {
                    val event = JSONObject(it)
                    if (event.optString("type") == "item.completed") event.optJSONObject("item")
                        ?.takeIf { item -> item.optString("type") == "agent_message" }?.optString("text") else null
                }.lastOrNull() }
                final.lineSequence().first() == review.reviewVerdict && final == last?.trim()?.replace("\r\n", "\n")
            }.getOrDefault(false)
        }
    }
    val agentWorkflow = AgentWorkflow(File(data, "agent-workflow.json"))
    private val runMonitor by lazy { AgentRunMonitor(
        executorFor = { cfg ->
            if (DesktopRuntime.windows) {
                WindowsAgentLauncher(File(data, "native-agent-runs"))
            } else {
                SshStaffExecutor(
                    gateway = LocalShell(),
                    profile = PcProfile(cfg.pcHost, cfg.pcPort, cfg.pcUser),
                    localScope = data.canonicalPath
                ) { resourceText("harness/run-agent.sh") }
            }
        },
        projectWorkspaceScript = { resourceText("harness/project_workspace.py") },
        agentRuns = agentRuns,
        agentWorkflow = agentWorkflow
    ) }
    fun activity(limit: Int) = AgentActivity.json(agentRuns.all(),agentWorkflow,limit)
    fun detail(target: ActivityTarget) = AgentActivity.detail(agentRuns,agentWorkflow,target)
    fun updatePermissions(current: AppSettings, proposed: AppSettings, save: () -> Unit) = runMonitor.updatePermissions(current,proposed,save)
    fun poll(settings: AppSettings) = runMonitor.poll(settings)
    fun stop(settings: AppSettings) = runMonitor.stopForHarnessSwitch(settings)
}
