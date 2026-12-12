package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant

/** A shell invocation may write files. A source read is repeatable. */
fun WorkspaceToolCatalog.registerFileTools(shell: ChatTool?, read: ChatTool, grants: () -> WorkspaceGrant) {
    if (shell != null) register(shell, "workspace") {
        val current = grants()
        current.permitsTool("shell") && current.permitsTool("bash")
    }
    register(read, effect = { WorkspaceToolEffect.REPEATABLE })
}
