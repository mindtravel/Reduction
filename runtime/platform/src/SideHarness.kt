package com.mindtravel.reduction.runtime.platform

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import java.io.File

/** What the desktop host hands to an optional harness that runs beside the selected task harness. */
class SideHarnessContext(
    val data: File,
    val privateRoots: List<File>,
    val platform: PlatformProcesses,
    val grants: () -> WorkspaceDirectoryGrants,
    val enabled: (pluginId: String) -> Boolean,
)

/** A harness with its own sessions and processes. The host knows it only through this contract. */
interface SideHarness {
    val id: String
    fun tools(): List<ChatTool>
    /** Runs [save] after stopping work that the changed directory grants no longer cover. */
    fun <T> updatePermissions(current: WorkspaceDirectoryGrants, proposed: WorkspaceDirectoryGrants, save: () -> T): T
    /** Runs [change] after stopping all work, for example before the plugin is disabled. */
    fun <T> changePermissions(change: () -> T): T
}

/** Installed side harnesses are discovered on the host classpath via ServiceLoader. */
fun interface SideHarnessFactory {
    fun create(context: SideHarnessContext): SideHarness
}
