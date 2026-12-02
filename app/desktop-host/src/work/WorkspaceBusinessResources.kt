package com.mindtravel.reduction.app.desktop.work

import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.workspace.tools.FrozenMaterialReader
import com.mindtravel.reduction.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.workspace.tools.WorkspaceMaterialTools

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
