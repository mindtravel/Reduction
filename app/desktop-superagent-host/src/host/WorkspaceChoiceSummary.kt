package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummary
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import java.io.File

/** What personal is. The CARD plugin words it, and it is fixed, so no rule elsewhere has to say where cards go. */
const val PERSONAL_WORKSPACE_ABOUT = CardReadTools.CARD_WORKSPACE_ABOUT

/**
 * What the assistant sees for one workspace. A grant marked personal always reads
 * [PERSONAL_WORKSPACE_ABOUT]. Any other workspace shows its stored summary, or what is actually
 * in its folder while nobody has summarised it, followed by whether its files may be changed.
 */
fun workspaceChoiceAbout(
    summary: WorkspaceSummary?,
    directory: AgentDirectory,
    names: List<String> = emptyList(),
    grant: WorkspaceGrant = WorkspaceGrant()
): String {
    if (grant.personal) return PERSONAL_WORKSPACE_ABOUT
    val text = summary?.text?.takeIf { it.isNotBlank() }
        ?: if (names.isEmpty()) "目录为空，没有文件" else "还没有摘要，目录里有：" + names.joinToString("、")
    return text + "，" + if (directory.writable) "可读写文件" else "只读"
}

/** The visible names directly under a workspace root, folders first, shortened to stay one line. */
fun topLevelNames(root: File, limit: Int = 12): List<String> {
    val entries = root.listFiles().orEmpty().filter { !it.name.startsWith(".") }
        .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name })
    val shown = entries.take(limit).map { file -> file.name.filter { !it.isISOControl() }.let { if (it.length > 24) it.take(24) + "…" else it } }
    return if (entries.size > limit) shown + "等 ${entries.size} 项" else shown
}
