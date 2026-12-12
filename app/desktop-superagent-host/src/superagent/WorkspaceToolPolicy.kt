package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

object WorkspaceToolPolicy {
    fun grants(workspace: WorkspaceGrant, main: Boolean): WorkspaceGrant =
        if (main) workspace.copy(card = workspace.card.intersect(setOf("read"))) else workspace

    /**
     * The Shell bounds a workspace session is actually held to. [foregroundSeconds] is how long a
     * call waits before the same process continues as a background job; [maximumSeconds] is the
     * largest `timeoutSeconds` the host accepts. A subagent (a child session) waits longer than the
     * orchestrator and a worker. The plugin's own 1..300 command-runtime bound is a different limit
     * and is deliberately not merged with these.
     */
    data class ShellLimit(val foregroundSeconds: Int, val maximumSeconds: Int)

    fun shellLimit(child: Boolean): ShellLimit =
        if (child) ShellLimit(foregroundSeconds = 60, maximumSeconds = 60)
        else ShellLimit(foregroundSeconds = 5, maximumSeconds = 30)

    fun acceptsShellTimeout(child: Boolean, timeout: Int): Boolean =
        timeout in 1..shellLimit(child).maximumSeconds

    // Pinned app/sessions.ts SLEEP: only a command position, not a quoted mention in another command.
    private val MAIN_SLEEP=Regex("""(?:^|[;&|({!`\n]|\b(?:do|then|else|elif|if|while|until|time|exec|nohup|command|env)\s)\s*(?:\S*\/)?sleep\b""")
    val JOB_TOOLS=listOf(
        ToolSpec("job_list","列出本会话和当前派工的 Shell 作业。",emptyList()),
        ToolSpec("job_output","读取 Shell 作业状态和结束后的输出。",listOf(
            ToolParam("job_id","后台作业 ID。"),ToolParam("wait","等待结束。",false,jsonType=JsonType.Boolean),
            ToolParam("timeout_ms","最多等待 5000 毫秒。",false,jsonType=JsonType.Integer))),
        ToolSpec("job_kill","请求停止本会话的 Shell 作业。",listOf(ToolParam("job_id","后台作业 ID。")))
    )
    val CHILD_TOOLS=listOf(
        ToolSpec("subagent","派一个独立子 Agent 处理当前工作区内的子任务。结论会自动回到本会话。",listOf(
            ToolParam("task","子任务和预期结果。"),ToolParam("title","子任务名称。",false))),
        ToolSpec("list_agents","查看本会话直接委托的子 Agent。",emptyList()),
        ToolSpec("send_message","向仍在运行的子 Agent 补充任务信息。",listOf(
            ToolParam("agent_id","子 Agent ID。"),ToolParam("message","补充信息。"))),
        ToolSpec("interrupt_agent","请求停止本会话委托的子 Agent。",listOf(ToolParam("agent_id","子 Agent ID。")))
    )
    fun mainRefusal(call:ToolCall,managed:Boolean):String? {
        val args=JSONObject(call.arguments)
        if(call.name=="shell") {
            if(MAIN_SLEEP.containsMatchIn(args.optString("command")))return "Reports and new candidates arrive as messages; end the turn instead of sleeping"
            val timeout=args.opt("timeoutSeconds")
            val maximum=shellLimit(child = false).maximumSeconds
            if((!managed || timeout!=null) && (timeout !is Int || !acceptsShellTimeout(child = false, timeout)))
                return "The main session requires timeoutSeconds between 1 and $maximum; end the turn instead of waiting"
        }
        if(call.name=="job_output" && args.optBoolean("wait")) {
            val timeout=args.opt("timeout_ms")
            if((!managed || timeout!=null) && (timeout !is Number || timeout.toDouble()>5000))
                return "The main session cannot wait longer than 5 seconds for a job"
        }
        return null
    }
}
