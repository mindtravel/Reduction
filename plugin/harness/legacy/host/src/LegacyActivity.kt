package com.mindtravel.reduction.plugin.harness.legacy.host

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.storage.RunLedger
import com.mindtravel.reduction.runtime.permissions.StaffRunGrants
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentActivity
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRunMonitor
import org.json.JSONObject
import java.io.File
import com.mindtravel.reduction.plugin.harness.legacy.core.ActivityTarget

class LegacyActivity(private val data: File, private val resourceText: (String) -> String,
                     openRunLedger: (File) -> RunLedger,
                     private val executorFor: (StaffRunGrants) -> com.mindtravel.reduction.runtime.api.workflow.StaffExecutor) {
    val agentRuns = run {
        val database = File(data, "harness.sqlite3")
        check(database.isFile || !File(data, "agent-runs.json").exists()) { "旧任务账本须先离线转换；原件未修改" }
        AgentRuns(openRunLedger(database), File(data, "agent-runs.json.events"))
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
        executorFor = executorFor,
        projectWorkspaceScript = { resourceText("harness/project_workspace.py") },
        agentRuns = agentRuns,
        agentWorkflow = agentWorkflow
    ) }
    fun activity(limit: Int) = AgentActivity.json(agentRuns.all(),agentWorkflow,limit)
    fun detail(target: ActivityTarget) = AgentActivity.detail(agentRuns,agentWorkflow,target)
    fun updatePermissions(current: StaffRunGrants, proposed: StaffRunGrants, save: () -> Unit) = runMonitor.updatePermissions(current,proposed,save)
    fun poll(settings: StaffRunGrants) = runMonitor.poll(settings)
    fun stop(settings: StaffRunGrants) = runMonitor.stopForHarnessSwitch(settings)
}
