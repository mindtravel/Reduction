package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import org.json.JSONObject

/**
 * When the master accepts a ticket, add one ordinary ticket input that tells the worker where
 * this workspace's memory cards live. It reuses the existing note input and changes no routing
 * decision: the ticket has already been created by the fixed engine.
 */
internal class WorkspaceMemoryNoteTools(
    private val wrapped: HarnessTools,
    private val runtime: WorkspaceRuntime,
    /** Workspace id to card folder names, read from the person's saved settings. */
    private val memory: () -> Map<String, List<String>>,
) : HarnessTools {
    override fun declarations(): List<ToolSpec> = wrapped.declarations()
    override fun prepare(calls: List<ToolCall>) = wrapped.prepare(calls)
    override fun presentation(call: ToolCall): ToolPresentation = wrapped.presentation(call)

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        val result = wrapped.execute(call, executionId, requestId)
        if (call.name == ROUTE && result.succeeded) runCatching { noteAccepted(result.text) }
        return result
    }

    private fun noteAccepted(result: String) {
        val byWorkspace = memory().filterValues { it.isNotEmpty() }
        if (byWorkspace.isEmpty()) return
        val rows = runCatching { JSONObject(result).getJSONArray("results") }.getOrNull() ?: return
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.optString("decision") != "accept") continue
            val ticketId = row.optJSONObject("ticket")?.optString("ticket_id")?.takeIf(String::isNotEmpty)
                ?: continue
            runtime.command {
                val ticket = runtime.store.tickets.get(ticketId) ?: return@command
                val trigger = ticket.origin.triggerId.let(runtime.store.triggers::get)
                val chosen = targets(trigger?.text.orEmpty(), byWorkspace)
                if (chosen.isEmpty()) return@command
                val line = memoryLine(chosen)
                if (ticket.inputs.any { it.kind == "note" && it.text == line }) return@command
                runCatching { runtime.engine.note(ticketId, line) }
            }.join()
        }
    }

    /** The workspace named in the message, else every binding the harness may reach. */
    private fun targets(text: String, byWorkspace: Map<String, List<String>>): List<String> {
        val mentioned = byWorkspace.filterKeys { workspace ->
            Regex("(?i)(?<![A-Za-z0-9_-])" + Regex.escape(workspace) + "(?![A-Za-z0-9_-])").containsMatchIn(text)
        }
        return (if (mentioned.isNotEmpty()) mentioned else byWorkspace).values.flatMap { it }.distinct()
    }

    private fun memoryLine(folders: List<String>): String =
        "这个工作区的记忆卡片在卡片文件夹：" + folders.joinToString("、") + "。成品卡片写到这些文件夹下。"

    private companion object { const val ROUTE = "orchestrator_route" }
}
