package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummary
import java.io.File

/**
 * What the assistant sees for one workspace: its stored summary followed by the facts the existing
 * grants already decide. A workspace nobody has summarised yet is described by [topLevelNames], so
 * a new workspace can be chosen before any work has run in it.
 */
fun workspaceChoiceAbout(summary: WorkspaceSummary?, directory: AgentDirectory, grant: WorkspaceGrant,
                         names: List<String> = emptyList()): String {
    val text = summary?.text?.takeIf { it.isNotBlank() }
        ?: names.takeIf { it.isNotEmpty() }?.let { "还没有摘要，目录里有：" + it.joinToString("、") }
        ?: "暂无摘要"
    val facts = buildList {
        add(if (directory.writable) "可读写文件" else "只读")
        if (grant.personal && "edit" in grant.card) add("可写卡")
    }
    return "$text，${facts.joinToString("，")}"
}

/** The visible names directly under a workspace root, folders first, shortened to stay one line. */
fun topLevelNames(root: File, limit: Int = 12): List<String> {
    val entries = root.listFiles().orEmpty().filter { !it.name.startsWith(".") }
        .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name })
    val shown = entries.take(limit).map { file -> file.name.filter { !it.isISOControl() }.let { if (it.length > 24) it.take(24) + "…" else it } }
    return if (entries.size > limit) shown + "等 ${entries.size} 项" else shown
}
