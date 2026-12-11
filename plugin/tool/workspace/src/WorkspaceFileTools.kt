package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect

/** A shell invocation may write files. A source read is repeatable. */
fun WorkspaceToolCatalog.registerFileTools(shell: ChatTool?, read: ChatTool) {
    if (shell != null) register(shell, "workspace")
    register(read, effect = { WorkspaceToolEffect.REPEATABLE })
}
