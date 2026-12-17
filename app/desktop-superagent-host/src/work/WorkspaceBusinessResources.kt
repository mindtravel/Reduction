package com.mindtravel.reduction.app.desktopsuperagent.work

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceMaterialTools

/** Resources supplied by this invocation. Their availability never changes an installed tool's wire schema. */
class WorkspaceBusinessResources(
    val cardReads: List<ChatTool>,
    val research: WorkspaceResearchTools? = null,
    val materials: WorkspaceMaterialTools? = null,
    val paperEnabled: () -> Boolean = { true },
    val discoveryEnabled: () -> Boolean = { true },
    val organizeEnabled: () -> Boolean = { true },
    /** The desk's to-do tool; null means this host keeps no to-dos and workers are not offered `todo`. */
    val memoTool: ChatTool? = null,
    val memoEnabled: () -> Boolean = { true },
    /** The main session's read-only settings guide tool; null keeps workers without it. */
    val settingsGuide: ChatTool? = null
)
