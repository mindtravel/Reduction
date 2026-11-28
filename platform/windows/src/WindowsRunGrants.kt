package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.tool.directoryBinding
import com.mindtravel.reduction.core.tool.workspaceDirectories
import org.json.JSONObject
import java.io.File

internal object WindowsRunGrants {
    fun permits(lease: JSONObject, settings: AppSettings): Boolean {
        val roots = workspaceDirectories(lease.getString("workspace"), settings.agentDirectories)
        val excluded = (settings.agentDirectories - roots.toSet()).map { it.path }
        if (DesktopRuntime.windows && WindowsAgentLauncher(File(DesktopRuntime.dataDir, "native-agent-runs"))
                .overlapsGrant(roots.map { it.path }, excluded)) return false
        return directoryBinding(roots) == lease.getString("binding") &&
            (if (lease.getBoolean("write")) settings.opencodeWriteEnabled else settings.opencodeEnabled)
    }

    @Synchronized
    fun update(records: File, current: AppSettings, proposed: AppSettings, save: () -> Unit) {
        if (current.agentDirectories == proposed.agentDirectories && current.opencodeEnabled == proposed.opencodeEnabled &&
            current.opencodeWriteEnabled == proposed.opencodeWriteEnabled) { save(); return }
        val launcher = WindowsAgentLauncher(records)
        if (records.exists()) for (run in requireNotNull(records.listFiles()) { "无法核对运行中的 Windows 执行单" }) {
            if (!run.isDirectory || File(run, "exit").isFile || !File(run, "folder").isFile) continue
            val authorized = runCatching { permits(JSONObject(File(run, "binding.json").readText()), proposed) }.getOrDefault(false)
            if (!authorized) launcher.stop(File(run, "folder").readText(), run.name)
        }
        save()
    }
}
