package com.mindtravel.reduction.app.desktopsuperagent.work

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.plugin.tool.workspace.FrozenMaterialReader
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceMaterialTools

/** Resources supplied by this invocation. Their availability never changes an installed tool's wire schema. */
class WorkspaceBusinessResources(
    val cardReads: List<ChatTool>,
    val research: WorkspaceResearchTools? = null,
    val materials: WorkspaceMaterialTools? = null,
    val paperEnabled: () -> Boolean = { true },
    val discoveryEnabled: () -> Boolean = { true },
    val materialsEnabled: () -> Boolean = { true },
    val organizeEnabled: () -> Boolean = { true },
    val originals: FrozenMaterialReader? = null
)
