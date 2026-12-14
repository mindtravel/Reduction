package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.prompt.ModelText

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
        ToolSpec("job_list",ModelText.text("tool/job_list/description"),emptyList()),
        ToolSpec("job_output",ModelText.text("tool/job_output/description"),listOf(
            ToolParam("job_id",ModelText.text("tool/job_output/param/job_id")),ToolParam("wait",ModelText.text("tool/job_output/param/wait"),false,jsonType=JsonType.Boolean),
            ToolParam("timeout_ms",ModelText.text("tool/job_output/param/timeout_ms"),false,jsonType=JsonType.Integer))),
        ToolSpec("job_kill",ModelText.text("tool/job_kill/description"),listOf(ToolParam("job_id",ModelText.text("tool/job_kill/param/job_id"))))
    )
    val CHILD_TOOLS=listOf(
        ToolSpec("subagent",ModelText.text("tool/subagent/description"),listOf(
            ToolParam("task",ModelText.text("tool/subagent/param/task")),ToolParam("title",ModelText.text("tool/subagent/param/title"),false))),
        ToolSpec("list_agents",ModelText.text("tool/list_agents/description"),emptyList()),
        ToolSpec("send_message",ModelText.text("tool/send_message/description"),listOf(
            ToolParam("agent_id",ModelText.text("tool/send_message/param/agent_id")),ToolParam("message",ModelText.text("tool/send_message/param/message")))),
        ToolSpec("interrupt_agent",ModelText.text("tool/interrupt_agent/description"),listOf(ToolParam("agent_id",ModelText.text("tool/interrupt_agent/param/agent_id"))))
    )
    fun mainRefusal(call:ToolCall,managed:Boolean):String? {
        val args=JSONObject(call.arguments)
        if(call.name=="shell") {
            if(MAIN_SLEEP.containsMatchIn(args.optString("command")))return ModelText.text("harness/superagent-beta/tool/refusal/sleep")
            val timeout=args.opt("timeoutSeconds")
            val maximum=shellLimit(child = false).maximumSeconds
            if((!managed || timeout!=null) && (timeout !is Int || !acceptsShellTimeout(child = false, timeout)))
                return ModelText.text("harness/superagent-beta/tool/refusal/timeout", "maximum" to maximum.toString())
        }
        if(call.name=="job_output" && args.optBoolean("wait")) {
            val timeout=args.opt("timeout_ms")
            if((!managed || timeout!=null) && (timeout !is Number || timeout.toDouble()>5000))
                return ModelText.text("harness/superagent-beta/tool/refusal/job_wait")
        }
        return null
    }
}
