package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

object WorkspaceToolPolicy {
    /** The main session's card effects are the one read-only set [TicketGrant.readOnly] also uses. */
    fun grants(workspace: WorkspaceGrant, main: Boolean): WorkspaceGrant =
        if (main) workspace.copy(card = workspace.card.intersect(TicketGrant.READ_EFFECTS)) else workspace

    const val DEFAULT_SHELL_TIMEOUT_SECONDS = 35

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
    fun mainRefusal(call:ToolCall):String? {
        val args=JSONObject(call.arguments)
        if(call.name=="shell" && MAIN_SLEEP.containsMatchIn(args.optString("command")))
            return ModelText.text("harness/superagent-beta/tool/refusal/sleep")
        return null
    }
}
