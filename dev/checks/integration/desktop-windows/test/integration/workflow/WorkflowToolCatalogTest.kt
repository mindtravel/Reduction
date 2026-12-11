package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WorkflowRole lists role tool names by hand, while each plugin declares its own tools. This test
 * compares the two sides without changing either table: a name on one side must be answered on the
 * other, or be listed here with the reason it is not.
 */
class WorkflowToolCatalogTest {
    // Tools the host builds and registers itself, not through a Plugin.tools declaration.
    private val hostProvided = mapOf(
        "read" to "WorkspaceReadTool reads workspace references through the host registry.",
        "card" to "CardTool is installed by WorkspaceTools.registerCard.",
        "organize_cards" to "WorkspaceMaterialTools registers the CARD organizer.",
        "arxiv_pdf" to "WorkspaceResearchTools registers the paper reader.",
        "alphaxiv_discover" to "WorkspaceResearchTools registers the discovery tool.",
        "shell" to "WorkspaceBash is registered by WorkspaceFileToolProvider.",
        "bash" to "Alias of the workspace shell capability.",
        "workspace_summary" to "WorkspaceSummaryTool is registered by WorkspaceFileToolProvider.",
        "subagent" to "SuperAgent registers the delegation tools in its own runtime.",
        "list_agents" to "SuperAgent registers the delegation tools in its own runtime.",
        "send_message" to "SuperAgent registers the delegation tools in its own runtime.",
        "interrupt_agent" to "SuperAgent registers the delegation tools in its own runtime.",
        "job_list" to "SuperAgent registers the shell job tools in its own runtime.",
        "job_output" to "SuperAgent registers the shell job tools in its own runtime.",
        "job_kill" to "SuperAgent registers the shell job tools in its own runtime.",
        "search_cards" to "CardReadTools registers the card reader.",
        "read_card" to "CardReadTools registers the card reader.",
        "orchestrator_report" to "The superagent runtime registers the orchestration tools.",
        "orchestrator_ack" to "The superagent runtime registers the orchestration tools.",
        "orchestrator_trigger_handback" to "The superagent runtime registers the orchestration tools.",
        "orchestrator_thread_unrelated" to "The superagent runtime registers the orchestration tools.",
    )

    // A role name the policy still accepts although no provider declares it. It gates the real
    // hand-over permission in maySubmit; the tool is send_request. Renaming it is a tools.json
    // key migration (read both spellings, write the old one until the Stable that reads both
    // ships), so it stays here until that migration lands.
    private val namedWithoutProvider = mapOf(
        "delegate_task" to "Gates maySubmit; the live hand-over tool is send_request. Proposed name: send_request.",
    )

    // Plugin-declared tools that no workflow role may be given today.
    private val unassignedPluginTools = mapOf(
        "render_article" to "Article rendering is a UI action, not a workflow role tool.",
        "email" to "Enabled per plugin settings, not by WorkflowRole.",
        "wechat" to "Enabled per plugin settings, not by WorkflowRole.",
        "zhihu" to "The Windows role is granted zhihu_cli only.",
        "mika_phone_task" to "Device capability granted to phone sessions, not a workflow role.",
        "mika_phone_status" to "Device capability granted to phone sessions, not a workflow role.",
        "mika_phone_reply" to "Device capability granted to phone sessions, not a workflow role.",
        "mika_phone_cancel" to "Device capability granted to phone sessions, not a workflow role.",
        "tailscale_status" to "Device transport capability, not a workflow role.",
        "tailscale_config_read" to "Device transport capability, not a workflow role.",
        "tailscale_config_write" to "Device transport capability, not a workflow role.",
        "opencode" to "Harness side engine, not a workflow tool.",
    )

    @Test fun roleToolSetsAndInstalledPluginToolsNameOnlyKnownProviders() {
        val pluginTools = PluginHost.shared().all.flatMap { it.tools }.toSet()
        val roleTools = WorkflowRole.entries.flatMap { it.supported }.toSet()

        assertEquals("role tools without a plugin, host entry or recorded gap",
            emptySet<String>(), roleTools - pluginTools - hostProvided.keys - namedWithoutProvider.keys)
        assertEquals("plugin tools missing from every role and from the no-role list",
            emptySet<String>(), pluginTools - roleTools - unassignedPluginTools.keys)
        assertTrue("a name cannot be both host-provided and unprovided",
            hostProvided.keys.intersect(namedWithoutProvider.keys).isEmpty())
        assertTrue("a tool cannot be both assigned to a role and unassigned",
            roleTools.intersect(unassignedPluginTools.keys).isEmpty())
    }
}
