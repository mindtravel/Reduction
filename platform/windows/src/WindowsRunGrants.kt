package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.permissions.WorkspaceRunGrants
import com.mindtravel.reduction.runtime.permissions.directoryBinding
import com.mindtravel.reduction.runtime.permissions.workspaceDirectories
import org.json.JSONObject
import java.io.File

internal object WindowsRunGrants {
    fun permits(platform: WindowsDesktopPlatform, lease: JSONObject, settings: WorkspaceRunGrants): Boolean {
        val roots = workspaceDirectories(lease.getString("workspace"), settings.agentDirectories)
        val excluded = (settings.agentDirectories - roots.toSet()).map { it.path }
        if (WindowsAgentLauncher(File(platform.paths.dataDir, "native-agent-runs"), platform)
                .overlapsGrant(roots.map { it.path }, excluded)) return false
        return directoryBinding(roots) == lease.getString("binding") &&
            (if (lease.getBoolean("write")) settings.opencodeWriteEnabled else settings.opencodeEnabled)
    }

    @Synchronized
    fun update(platform: WindowsDesktopPlatform, records: File, current: WorkspaceRunGrants, proposed: WorkspaceRunGrants, save: () -> Unit) {
        if (current.agentDirectories == proposed.agentDirectories && current.opencodeEnabled == proposed.opencodeEnabled &&
            current.opencodeWriteEnabled == proposed.opencodeWriteEnabled) { save(); return }
        val launcher = WindowsAgentLauncher(records, platform)
        if (records.exists()) for (run in requireNotNull(records.listFiles()) { "无法核对运行中的 Windows 执行单" }) {
            if (!run.isDirectory || File(run, "exit").isFile || !File(run, "folder").isFile) continue
            val authorized = runCatching { permits(platform, JSONObject(File(run, "binding.json").readText()), proposed) }.getOrDefault(false)
            if (!authorized) launcher.stop(File(run, "folder").readText(), run.name)
        }
        save()
    }
}
