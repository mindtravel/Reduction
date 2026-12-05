package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummary

/**
 * What the assistant sees for one workspace: its stored summary followed by the facts the existing
 * grants already decide. A missing summary reads as "暂无摘要"; the card fact never appears elsewhere.
 */
fun workspaceChoiceAbout(summary: WorkspaceSummary?, directory: AgentDirectory, grant: WorkspaceGrant): String {
    val text = summary?.text?.takeIf { it.isNotBlank() } ?: "暂无摘要"
    val facts = buildList {
        add(if (directory.writable) "可读写文件" else "只读")
        if (grant.personal && "edit" in grant.card) add("可写卡")
    }
    return "$text，${facts.joinToString("，")}"
}
