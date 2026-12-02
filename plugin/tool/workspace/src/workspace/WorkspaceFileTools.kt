package com.mindtravel.reduction.workspace.tools

import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.core.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.core.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.permissions.grants.WorkspaceGrant

/** A shell invocation may write files. A source read is repeatable. */
fun WorkspaceToolCatalog.registerFileTools(shell: ChatTool?, read: ChatTool, grants: () -> WorkspaceGrant) {
    if (shell != null) register(shell, "workspace") {
        val current = grants()
        current.permitsTool("shell") && current.permitsTool("bash")
    }
    register(read, effect = { WorkspaceToolEffect.REPEATABLE })
}
